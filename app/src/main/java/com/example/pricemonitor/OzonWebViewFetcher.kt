package com.example.pricemonitor

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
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
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

data class OzonWebViewResult(
    val sitePrice: Double?,
    val cardPrice: Double?,
    val debugStatus: String
)

object OzonWebViewFetcher {

    suspend fun fetchPricesBatch(
        context: Context,
        skuList: List<Long>,
        onProgress: ((current: Int, total: Int, sku: Long) -> Unit)? = null
    ): Map<Long, OzonWebViewResult> = coroutineScope {
        if (skuList.isEmpty()) return@coroutineScope emptyMap()

        val results = mutableMapOf<Long, OzonWebViewResult>()
        val semaphore = Semaphore(5)
        var completed = 0

        val jobs = skuList.map { sku ->
            async(Dispatchers.Default) {
                semaphore.withPermit {
                    val res = fetchSingleSku(context, sku)
                    synchronized(results) {
                        results[sku] = res
                        completed++
                        onProgress?.invoke(completed, skuList.size, sku)
                    }
                }
            }
        }
        jobs.awaitAll()

        // Докачка при сбое (retry в 2 потока)
        val failedSkus = skuList.filter { sku ->
            val r = results[sku]
            r == null || (r.sitePrice == null && r.cardPrice == null)
        }
        if (failedSkus.isNotEmpty()) {
            val retrySemaphore = Semaphore(2)
            failedSkus.map { sku ->
                async(Dispatchers.Default) {
                    retrySemaphore.withPermit {
                        val retryRes = fetchSingleSku(context, sku)
                        if (retryRes.sitePrice != null || retryRes.cardPrice != null) {
                            synchronized(results) {
                                results[sku] = retryRes
                            }
                        }
                    }
                }
            }.awaitAll()
        }

        results
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetchSingleSku(context: Context, sku: Long): OzonWebViewResult =
        withContext(Dispatchers.Main) {
            val result = withTimeoutOrNull(14000L) {
                suspendCancellableCoroutine<OzonWebViewResult> { cont ->
                    val webView = WebView(context.applicationContext)
                    val handler = Handler(Looper.getMainLooper())
                    var isFinished = false

                    fun finish(res: OzonWebViewResult) {
                        if (isFinished) return
                        isFinished = true
                        handler.removeCallbacksAndMessages(null)
                        try {
                            webView.stopLoading()
                            webView.destroy()
                        } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(res)
                    }

                    cont.invokeOnCancellation {
                        handler.post { finish(OzonWebViewResult(null, null, "Отменено")) }
                    }

                    webView.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        loadsImagesAutomatically = false
                        blockNetworkImage = true
                        cacheMode = WebSettings.LOAD_NO_CACHE
                    }

                    val extractJs = """
                        (function() {
                            try {
                                var html = document.documentElement ? document.documentElement.innerHTML : '';
                                var text = document.body ? document.body.innerText : '';
                                var cardPrice = null;
                                var sitePrice = null;

                                var cardMatch = text.match(/([0-9\s\u00A0\u202F]+)\s*₽[^\n]{0,40}С\s*банками\s*Ozon/i);
                                if (cardMatch) {
                                    cardPrice = parseFloat(cardMatch[1].replace(/[^0-9]/g, ''));
                                }
                                if (!cardPrice) {
                                    var anyRub = text.match(/([0-9\s\u00A0\u202F]{2,10})\s*₽/);
                                    if (anyRub) {
                                        var val = parseFloat(anyRub[1].replace(/[^0-9]/g, ''));
                                        if (val > 50) cardPrice = val;
                                    }
                                }

                                var schemaRegex = /"price"\s*:\s*"(\d+)"\s*,\s*"priceCurrency"\s*:\s*"RUB"\s*,\s*"sku"\s*:\s*"$sku"/;
                                var schemaMatch = html.match(schemaRegex);
                                if (!schemaMatch) {
                                    var altRegex = /"sku"\s*:\s*"$sku"[\s\S]{0,200}?"price"\s*:\s*"(\d+)"/;
                                    schemaMatch = html.match(altRegex);
                                }
                                if (schemaMatch) {
                                    sitePrice = parseFloat(schemaMatch[1]);
                                }

                                if (!sitePrice) {
                                    var otherBankMatch = text.match(/([0-9\s\u00A0\u202F]+)\s*₽[^\n]{0,40}С\s*другими\s*банками/i);
                                    if (otherBankMatch) {
                                        sitePrice = parseFloat(otherBankMatch[1].replace(/[^0-9]/g, ''));
                                    }
                                }

                                return JSON.stringify({
                                    sitePrice: sitePrice || 0,
                                    cardPrice: cardPrice || 0,
                                    title: document.title || ''
                                });
                            } catch (e) {
                                return JSON.stringify({ error: e.toString() });
                            }
                        })();
                    """.trimIndent()

                    var attempts = 0
                    val pollRunnable = object : Runnable {
                        override fun run() {
                            if (isFinished) return
                            attempts++
                            webView.evaluateJavascript(extractJs) { raw ->
                                if (isFinished) return@evaluateJavascript
                                try {
                                    // evaluateJavascript возвращает результат как JSON-строку ("{\"a\":1}"):
                                    // JSONTokener корректно снимает кавычки и экранирование.
                                    val cleaned = try {
                                        (JSONTokener(raw ?: "").nextValue() as? String)?.trim() ?: ""
                                    } catch (_: Exception) { "" }
                                    if (cleaned.startsWith("{")) {
                                        val json = JSONObject(cleaned)
                                        val sPrice = json.optDouble("sitePrice", 0.0).takeIf { it > 0 }
                                        val cPrice = json.optDouble("cardPrice", 0.0).takeIf { it > 0 }
                                        val title = json.optString("title", "")

                                        if (cPrice != null || sPrice != null) {
                                            val finalSite = sPrice ?: cPrice
                                            val finalCard = cPrice ?: sPrice
                                            finish(
                                                OzonWebViewResult(
                                                    sitePrice = finalSite,
                                                    cardPrice = finalCard,
                                                    debugStatus = "SKU $sku: Сайт=${finalSite?.toInt()}₽ | OzonКарта=${finalCard?.toInt()}₽"
                                                )
                                            )
                                            return@evaluateJavascript
                                        }
                                        if (attempts >= 20) {
                                            finish(OzonWebViewResult(null, null, "SKU $sku: пусто ($title)"))
                                            return@evaluateJavascript
                                        }
                                    }
                                } catch (_: Exception) {}
                                if (attempts >= 20) {
                                    finish(OzonWebViewResult(null, null, "SKU $sku: страница не отдала цену (возможна антибот-защита Ozon)"))
                                    return@evaluateJavascript
                                }
                                handler.postDelayed(this, 350L)
                            }
                        }
                    }

                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            handler.postDelayed(pollRunnable, 400L)
                        }
                    }

                    webView.loadUrl("https://www.ozon.ru/product/$sku/")
                }
            }
            result ?: OzonWebViewResult(null, null, "SKU $sku: таймаут WebView")
        }
}
