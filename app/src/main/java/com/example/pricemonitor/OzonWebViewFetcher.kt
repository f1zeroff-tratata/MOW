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
import kotlin.coroutines.resume

data class OzonWebViewResult(
    val sitePrice: Double?,
    val cardPrice: Double?,
    val debugStatus: String
)

object OzonWebViewFetcher {

    suspend fun fetchPricesBatch(
        context: Context,
        skus: List<Long>,
        onProgress: (done: Int, total: Int, sku: Long) -> Unit = { _, _, _ -> }
    ): Map<Long, OzonWebViewResult> {
        if (skus.isEmpty()) return emptyMap()
        val results = java.util.concurrent.ConcurrentHashMap<Long, OzonWebViewResult>()
        val semaphore = Semaphore(5)
        val completed = java.util.concurrent.atomic.AtomicInteger(0)

        // Основной проход в 5 потоков
        coroutineScope {
            skus.map { sku ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val res = fetchSingleSku(context, sku)
                        results[sku] = res
                        val doneCount = completed.incrementAndGet()
                        withContext(Dispatchers.Main) {
                            onProgress(doneCount, skus.size, sku)
                        }
                    }
                }
            }.awaitAll()
        }

        // Автоматическая докачка товаров, где не удалось получить цену с первой попытки
        val failedSkus = skus.filter { sku ->
            val r = results[sku]
            r == null || (r.sitePrice == null && r.cardPrice == null)
        }
        if (failedSkus.isNotEmpty()) {
            val retrySemaphore = Semaphore(2)
            coroutineScope {
                failedSkus.map { sku ->
                    async(Dispatchers.IO) {
                        retrySemaphore.withPermit {
                            val retryRes = fetchSingleSku(context, sku)
                            if (retryRes.sitePrice != null || retryRes.cardPrice != null) {
                                results[sku] = retryRes
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        return results
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetchSingleSku(context: Context, sku: Long): OzonWebViewResult {
        val result = withTimeoutOrNull(14_000L) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<OzonWebViewResult> { cont ->
                    val webView = WebView(context.applicationContext)
                    val handler = Handler(Looper.getMainLooper())
                    var finished = false

                    fun cleanupAndResume(res: OzonWebViewResult) {
                        if (finished) return
                        finished = true
                        handler.removeCallbacksAndMessages(null)
                        try {
                            webView.stopLoading()
                            webView.loadUrl("about:blank")
                            webView.destroy()
                        } catch (_: Exception) {
                        }
                        if (cont.isActive) {
                            cont.resume(res)
                        }
                    }

                    cont.invokeOnCancellation {
                        handler.post {
                            cleanupAndResume(OzonWebViewResult(null, null, "SKU: $sku | Отменено"))
                        }
                    }

                    val settings = webView.settings
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.blockNetworkImage = true
                    settings.loadsImagesAutomatically = false
                    settings.cacheMode = WebSettings.LOAD_DEFAULT

                    val extractJs = """
                        (function() {
                            var html = document.documentElement ? document.documentElement.innerHTML : '';
                            var text = document.body ? document.body.innerText : '';
                            if (!html || html.length < 500) {
                                return JSON.stringify({card: null, regular: null, ready: false});
                            }

                            var cardPrice = null;
                            var regularPrice = null;

                            // 1. Поиск в JSON-структурах внутри HTML ("cardPrice":"7 880 ₽", "price":"8 756 ₽")
                            var jsonCard = html.match(/"cardPrice"\s*:\s*"([0-9\s\u00A0\u202F]+)\s*₽"/);
                            if (jsonCard && jsonCard[1]) {
                                cardPrice = parseInt(jsonCard[1].replace(/[^0-9]/g, ''), 10);
                            }

                            var jsonReg = html.match(/"price"\s*:\s*"([0-9\s\u00A0\u202F]+)\s*₽"/);
                            if (jsonReg && jsonReg[1]) {
                                regularPrice = parseInt(jsonReg[1].replace(/[^0-9]/g, ''), 10);
                            }

                            // 2. Поиск по фразам "С банками Ozon" и "С другими банками" в HTML/тексте
                            var cleanHtml = html.replace(/<[^>]+>/g, ' ').replace(/&nbsp;|&#160;/g, ' ');
                            if (!cardPrice) {
                                var mCard = cleanHtml.match(/([0-9][0-9\s\u00A0\u202F]{1,9})\s*₽[^0-9]{0,60}[Сс]\s*банками\s*Ozon/i);
                                if (mCard && mCard[1]) {
                                    cardPrice = parseInt(mCard[1].replace(/[^0-9]/g, ''), 10);
                                }
                            }
                            if (!regularPrice) {
                                var mOther = cleanHtml.match(/([0-9][0-9\s\u00A0\u202F]{1,9})\s*₽[^0-9]{0,60}[Сс]\s*другими\s*банками/i);
                                if (mOther && mOther[1]) {
                                    regularPrice = parseInt(mOther[1].replace(/[^0-9]/g, ''), 10);
                                }
                            }

                            // 3. Запасной поиск по видимым ценам на экране
                            if (!cardPrice && text) {
                                var allMatches = text.match(/([0-9][0-9\s\u00A0\u202F]{1,9})\s*₽/g);
                                if (allMatches && allMatches.length > 0) {
                                    for (var i = 0; i < allMatches.length; i++) {
                                        var num = parseInt(allMatches[i].replace(/[^0-9]/g, ''), 10);
                                        if (num >= 300 && num < 500000) {
                                            cardPrice = num;
                                            break;
                                        }
                                    }
                                }
                            }

                            if (cardPrice && (!regularPrice || regularPrice < cardPrice)) {
                                regularPrice = cardPrice;
                            }

                            var ready = (cardPrice !== null && cardPrice > 0);
                            return JSON.stringify({
                                card: cardPrice,
                                regular: regularPrice,
                                ready: ready
                            });
                        })();
                    """.trimIndent()

                    var attempts = 0
                    fun pollDom() {
                        if (finished) return
                        attempts++
                        webView.evaluateJavascript(extractJs) { rawResult ->
                            if (finished) return@evaluateJavascript
                            try {
                                val unquoted = if (rawResult != null && rawResult.startsWith("\"") && rawResult.endsWith("\"")) {
                                    JSONObject("{\"v\":$rawResult}").getString("v")
                                } else {
                                    rawResult ?: "{}"
                                }
                                val obj = JSONObject(unquoted)
                                val ready = obj.optBoolean("ready", false)
                                val card = if (obj.isNull("card")) null else obj.optDouble("card").takeIf { it > 0 }
                                val reg = if (obj.isNull("regular")) null else obj.optDouble("regular").takeIf { it > 0 }

                                if (ready || attempts >= 18) {
                                    val cStr = card?.toInt()?.toString() ?: "—"
                                    val rStr = reg?.toInt()?.toString() ?: "—"
                                    val status = "SKU: $sku | Без карты: $rStr ₽ | Ozon Карта: $cStr ₽"
                                    cleanupAndResume(OzonWebViewResult(reg ?: card, card ?: reg, status))
                                } else {
                                    handler.postDelayed({ pollDom() }, 350L)
                                }
                            } catch (e: Exception) {
                                if (attempts >= 18) {
                                    cleanupAndResume(OzonWebViewResult(null, null, "SKU: $sku | Ошибка разбора DOM"))
                                } else {
                                    handler.postDelayed({ pollDom() }, 350L)
                                }
                            }
                        }
                    }

                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            handler.postDelayed({ pollDom() }, 400L)
                        }
                    }

                    webView.loadUrl("https://www.ozon.ru/product/$sku/")
                }
            }
        }
        return result ?: OzonWebViewResult(null, null, "SKU: $sku | Таймаут витрины")
    }
}
