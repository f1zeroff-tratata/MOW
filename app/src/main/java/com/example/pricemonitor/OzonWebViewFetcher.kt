package com.example.pricemonitor

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class OzonStorefrontPrices(
    val sitePrice: Double?,
    val cardPrice: Double?,
    val debugInfo: String
)

object OzonWebViewFetcher {

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private var cachedCookies: String? = null
    private var lastCookieTime: Long = 0L

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun ensureCookies(context: Context): String {
        val now = System.currentTimeMillis()
        val existing = cachedCookies
        if (!existing.isNullOrEmpty() && (now - lastCookieTime) < 10 * 60 * 1000L) {
            return existing
        }

        val freshCookie = withTimeoutOrNull(14000L) {
            suspendCancellableCoroutine { continuation ->
                Handler(Looper.getMainLooper()).post {
                    try {
                        val webView = WebView(context.applicationContext)
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(webView, true)

                        webView.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            loadsImagesAutomatically = false
                            blockNetworkImage = true
                            cacheMode = WebSettings.LOAD_DEFAULT
                            userAgentString = DESKTOP_UA
                        }

                        var done = false
                        val handler = Handler(Looper.getMainLooper())

                        fun finish(cookieStr: String) {
                            if (!done && continuation.isActive) {
                                done = true
                                try {
                                    webView.stopLoading()
                                    webView.destroy()
                                } catch (_: Exception) {}
                                continuation.resume(cookieStr)
                            }
                        }

                        fun checkCookieLoop(attempt: Int) {
                            if (done) return
                            val c = cm.getCookie("https://www.ozon.ru") ?: ""
                            if ((c.contains("__Secure-ab-group") || c.contains("abt_data") || c.contains("xcid")) && attempt >= 2) {
                                finish(c)
                            } else if (attempt < 6) {
                                handler.postDelayed({ checkCookieLoop(attempt + 1) }, 700L)
                            } else {
                                finish(c)
                            }
                        }

                        webView.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                return false
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                handler.postDelayed({ checkCookieLoop(1) }, 1200L)
                            }
                        }

                        webView.loadUrl("https://www.ozon.ru/")
                    } catch (_: Exception) {
                        if (continuation.isActive) continuation.resume("")
                    }
                }
            }
        } ?: ""

        if (freshCookie.isNotEmpty()) {
            cachedCookies = freshCookie
            lastCookieTime = System.currentTimeMillis()
        }
        return freshCookie
    }

    suspend fun fetchPricesBatch(
        context: Context,
        skus: List<Long>,
        onProgress: ((String) -> Unit)? = null
    ): Map<Long, OzonStorefrontPrices> = coroutineScope {
        if (skus.isEmpty()) return@coroutineScope emptyMap()

        onProgress?.invoke("Получение антибот-cookie Ozon (1 раз)...")
        val cookieHeader = ensureCookies(context)

        if (cookieHeader.isEmpty()) {
            return@coroutineScope skus.associateWith {
                OzonStorefrontPrices(null, null, "Не удалось получить cookie Ozon")
            }
        }

        onProgress?.invoke("Быстрая загрузка цен Ozon (" + skus.size + " шт.)...")
        val semaphore = Semaphore(4)

        val results = skus.map { sku ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    sku to fetchSingleViaJsonApi(sku, cookieHeader)
                }
            }
        }.awaitAll()

        results.toMap()
    }

    private fun fetchSingleViaJsonApi(sku: Long, cookieHeader: String): OzonStorefrontPrices {
        return try {
            val apiUrl = "https://www.ozon.ru/api/entrypoint-api.bx/page/json/v2?url=%2Fproduct%2F$sku%2F"
            val request = Request.Builder()
                .url(apiUrl)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Language", "ru-RU,ru;q=0.9")
                .header("Referer", "https://www.ozon.ru/product/$sku/")
                .header("x-o3-app-name", "dweb_client")
                .header("Cookie", cookieHeader)
                .build()

            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 403 || response.code == 429) {
                        cachedCookies = null
                    }
                    return OzonStorefrontPrices(null, null, "HTTP " + response.code + " от витрины Ozon")
                }

                val body = response.body?.string() ?: ""
                if (body.isEmpty()) {
                    return OzonStorefrontPrices(null, null, "Пустой ответ JSON витрины")
                }

                parsePricesFromEntrypointJson(body)
            }
        } catch (e: Exception) {
            cachedCookies = null
            OzonStorefrontPrices(null, null, "Сбой JSON запроса: " + (e.message ?: "ошибка"))
        }
    }

    private fun parsePricesFromEntrypointJson(rawJson: String): OzonStorefrontPrices {
        val clean = rawJson.replace("\\\"", "\"")
            .replace("\\\\u00A0", " ")
            .replace("\\\\u2009", " ")
            .replace("\\\\u202F", " ")
            .replace("\u00A0", " ")
            .replace("\u2009", " ")
            .replace("\u202F", " ")

        val cardMatch = Regex("\"cardPrice\"\\s*:\\s*\"([0-9\\s]{2,10})").find(clean)
        val priceMatch = Regex("\"price\"\\s*:\\s*\"([0-9\\s]{2,10})").find(clean)

        val cardPrice = cardMatch?.groupValues?.get(1)?.replace(Regex("[^0-9]"), "")?.toDoubleOrNull()
        val sitePrice = priceMatch?.groupValues?.get(1)?.replace(Regex("[^0-9]"), "")?.toDoubleOrNull()

        return if (cardPrice != null || sitePrice != null) {
            val finalSite = sitePrice ?: cardPrice
            val finalCard = cardPrice ?: sitePrice
            val sStr = finalSite?.toInt()?.toString() ?: "—"
            val cStr = finalCard?.toInt()?.toString() ?: "—"
            OzonStorefrontPrices(
                sitePrice = finalSite,
                cardPrice = finalCard,
                debugInfo = "Hybrid JSON OK | Сайт: " + sStr + "₽ | OzonКарта: " + cStr + "₽"
            )
        } else {
            OzonStorefrontPrices(null, null, "JSON получен, но поля cardPrice/price не найдены")
        }
    }
}
