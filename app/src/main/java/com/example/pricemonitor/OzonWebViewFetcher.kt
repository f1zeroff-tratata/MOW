package com.example.pricemonitor

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayInputStream

data class OzonWebViewResult(
    val sitePrice: Double?,
    val cardPrice: Double?,
    val debugStatus: String
)

object OzonWebViewFetcher {

    private val emptyBytes = ByteArray(0)

    suspend fun fetchPricesBatch(
        context: Context,
        skuMap: Map<String, Long>,
        onProgress: ((current: Int, total: Int, offerId: String) -> Unit)? = null
    ): Map<String, OzonWebViewResult> = coroutineScope {
        if (skuMap.isEmpty()) return@coroutineScope emptyMap()

        val results = mutableMapOf<String, OzonWebViewResult>()
        val entries = skuMap.entries.toList()
        val total = entries.size
        var completedCount = 0

        // Пул на 5 параллельных потоков WebView
        val semaphore = Semaphore(5)

        val initialDeferreds = entries.map { (offerId, sku) ->
            async {
                semaphore.withPermit {
                    val res = fetchSingleSku(context, sku)
                    synchronized(results) {
                        results[offerId] = res
                        completedCount++
                        onProgress?.invoke(completedCount, total, offerId)
                    }
                }
            }
        }
        initialDeferreds.awaitAll()

        // Автоматическая докачка (retry в 2 потока) для товаров, где не удалось получить цены
        val failedEntries = entries.filter { (offerId, _) ->
            val r = results[offerId]
            r == null || (r.sitePrice == null && r.cardPrice == null)
        }

        if (failedEntries.isNotEmpty()) {
            val retrySemaphore = Semaphore(2)
            failedEntries.map { (offerId, sku) ->
                async {
                    retrySemaphore.withPermit {
                        val res = fetchSingleSku(context, sku)
                        if (res.sitePrice != null || res.cardPrice != null) {
                            synchronized(results) {
                                results[offerId] = res.copy(debugStatus = res.debugStatus + " (retry OK)")
                            }
                        }
                    }
                }
            }.awaitAll()
        }

        return@coroutineScope results
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetchSingleSku(context: Context, sku: Long): OzonWebViewResult {
        val deferred = CompletableDeferred<OzonWebViewResult>()
        val mainHandler = Handler(Looper.getMainLooper())
        var webViewRef: WebView? = null

        val jsExtractScript = """
            (function() {
                try {
                    var html = document.documentElement.innerHTML || '';
                    var text = document.body ? (document.body.innerText || '') : '';
                    var skuStr = '$sku';

                    var sitePrice = null;
                    var cardPrice = null;

                    // 1. Поиск цены без Ozon Карты ("С другими банками") в JSON микроразметки Schema.org / гидратации
                    var schemaRegex = new RegExp('"price"\\s*:\\s*"(\\d+)"\\s*,\\s*"priceCurrency"\\s*:\\s*"RUB"\\s*,\\s*"sku"\\s*:\\s*"' + skuStr + '"');
                    var schemaMatch = html.match(schemaRegex);
                    if (!schemaMatch) {
                        var revRegex = new RegExp('"sku"\\s*:\\s*"' + skuStr + '"[^}]{0,200}?"price"\\s*:\\s*"(\\d+)"');
                        schemaMatch = html.match(revRegex);
                    }
                    if (schemaMatch && schemaMatch[1]) {
                        sitePrice = parseFloat(schemaMatch[1]);
                    }

                    // 2. Поиск цены с Ozon Картой ("С банками Ozon") и резервный поиск по тексту
                    var cardMatch = text.match(/([0-9][0-9\s\u00A0\u2009\u202F]{0,12})\s*₽\s*(?:С банками Ozon|Ozon Карт)/i);
                    if (cardMatch && cardMatch[1]) {
                        cardPrice = parseFloat(cardMatch[1].replace(/[^0-9]/g, ''));
                    }

                    var otherBankMatch = text.match(/([0-9][0-9\s\u00A0\u2009\u202F]{0,12})\s*₽\s*С другими банками/i);
                    if (otherBankMatch && otherBankMatch[1]) {
                        var parsedOther = parseFloat(otherBankMatch[1].replace(/[^0-9]/g, ''));
                        if (parsedOther > 0) sitePrice = parsedOther;
                    }

                    // Резервный поиск первой крупной цены на карточке, если Ozon Карта не выделилась
                    if (!cardPrice) {
                        var allRub = text.match(/([0-9][0-9\s\u00A0\u2009\u202F]{1,10})\s*₽/g);
                        if (allRub) {
                            for (var i = 0; i < allRub.length; i++) {
                                var num = parseFloat(allRub[i].replace(/[^0-9]/g, ''));
                                if (num >= 100) {
                                    cardPrice = num;
                                    break;
                                }
                            }
                        }
                    }

                    return JSON.stringify({
                        sitePrice: sitePrice,
                        cardPrice: cardPrice,
                        title: document.title || ''
                    });
                } catch (e) {
                    return JSON.stringify({ error: e.toString() });
                }
            })();
        """.trimIndent()

        withContext(Dispatchers.Main) {
            try {
                val webView = WebView(context.applicationContext)
                webViewRef = webView

                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    blockNetworkImage = true
                    loadsImagesAutomatically = false
                    cacheMode = WebSettings.LOAD_DEFAULT
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                }

                var isPolling = false
                var attempts = 0
                val maxAttempts = 22

                fun pollDom() {
                    if (deferred.isCompleted) return
                    attempts++
                    webView.evaluateJavascript(jsExtractScript) { rawJson ->
                        if (deferred.isCompleted) return@evaluateJavascript
                        try {
                            val cleanJson = rawJson?.trim()?.removeSurrounding(""")
                                ?.replace("\\\"", """)
                                ?.replace("\\\\", "\\") ?: "{}"
                            val obj = JSONObject(cleanJson)

                            val sPrice = if (obj.has("sitePrice") && !obj.isNull("sitePrice")) obj.getDouble("sitePrice").takeIf { it > 0 } else null
                            val cPrice = if (obj.has("cardPrice") && !obj.isNull("cardPrice")) obj.getDouble("cardPrice").takeIf { it > 0 } else null
                            val title = obj.optString("title", "")

                            if (cPrice != null || sPrice != null) {
                                val finalSite = sPrice ?: cPrice
                                val finalCard = cPrice ?: sPrice
                                val status = "SKU: $sku | Сайт: ${finalSite?.toInt() ?: "—"}₽ | OzonКарта: ${finalCard?.toInt() ?: "—"}₽"
                                deferred.complete(OzonWebViewResult(finalSite, finalCard, status))
                            } else if (attempts >= maxAttempts) {
                                val reason = if (title.contains("Antibot", ignoreCase = true) || title.contains("Доступ", ignoreCase = true)) {
                                    "Антибот-проверка ($title)"
                                } else {
                                    "Таймаут DOM ($title)"
                                }
                                deferred.complete(OzonWebViewResult(null, null, "SKU: $sku | $reason"))
                            } else {
                                mainHandler.postDelayed({ pollDom() }, 350)
                            }
                        } catch (e: Exception) {
                            if (attempts >= maxAttempts) {
                                deferred.complete(OzonWebViewResult(null, null, "SKU: $sku | Ошибка парсинга: ${e.message}"))
                            } else {
                                mainHandler.postDelayed({ pollDom() }, 350)
                            }
                        }
                    }
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val url = request?.url?.toString()?.lowercase() ?: return null
                        if (url.endsWith(".png") || url.endsWith(".jpg") || url.endsWith(".jpeg") ||
                            url.endsWith(".webp") || url.endsWith(".gif") || url.endsWith(".svg") ||
                            url.endsWith(".woff2") || url.endsWith(".ttf") || url.contains("mc.yandex.ru")
                        ) {
                            return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(emptyBytes))
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (!isPolling && !deferred.isCompleted) {
                            isPolling = true
                            mainHandler.postDelayed({ pollDom() }, 350)
                        }
                    }
                }

                webView.loadUrl("https://www.ozon.ru/product/$sku/")
            } catch (e: Exception) {
                if (!deferred.isCompleted) {
                    deferred.complete(OzonWebViewResult(null, null, "SKU: $sku | Исключение WebView: ${e.message}"))
                }
            }
        }

        val result = withTimeoutOrNull(11000L) {
            deferred.await()
        } ?: OzonWebViewResult(null, null, "SKU: $sku | Общий таймаут 11с")

        withContext(Dispatchers.Main) {
            try {
                webViewRef?.stopLoading()
                webViewRef?.destroy()
            } catch (_: Exception) {
            }
        }

        return result
    }
}
