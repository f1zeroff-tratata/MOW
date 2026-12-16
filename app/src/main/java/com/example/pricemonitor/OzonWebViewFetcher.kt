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

data class OzonStorefrontPrices(
    val regularPrice: Double?,
    val ozonCardPrice: Double?,
    val debugInfo: String
)

object OzonWebViewFetcher {

    suspend fun fetchPricesBatch(
        context: Context,
        skus: List<Long>,
        onProgress: (done: Int, total: Int) -> Unit
    ): Map<Long, OzonStorefrontPrices> = coroutineScope {
        val results = mutableMapOf<Long, OzonStorefrontPrices>()
        if (skus.isEmpty()) return@coroutineScope results

        val semaphore = Semaphore(5)
        var completed = 0
        val total = skus.size

        val firstPass = skus.map { sku ->
            async {
                semaphore.withPermit {
                    val res = fetchPriceForSku(context, sku)
                    completed++
                    onProgress(completed, total)
                    Pair(sku, res)
                }
            }
        }.awaitAll()

        val failedSkus = mutableListOf<Long>()
        firstPass.forEach { (sku, res) ->
            results[sku] = res
            if (res.ozonCardPrice == null && res.regularPrice == null) {
                failedSkus.add(sku)
            }
        }

        for (sku in failedSkus) {
            val retryRes = fetchPriceForSku(context, sku)
            if (retryRes.ozonCardPrice != null || retryRes.regularPrice != null) {
                results[sku] = retryRes
            }
        }

        return@coroutineScope results
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetchPriceForSku(context: Context, sku: Long): OzonStorefrontPrices {
        return withTimeoutOrNull(11000L) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val webView = WebView(context.applicationContext)
                    val handler = Handler(Looper.getMainLooper())
                    var isFinished = false

                    fun cleanupAndResume(result: OzonStorefrontPrices) {
                        if (isFinished) return
                        isFinished = true
                        handler.removeCallbacksAndMessages(null)
                        try {
                            webView.stopLoading()
                            webView.destroy()
                        } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(result)
                    }

                    val settings = webView.settings
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.blockNetworkImage = true
                    settings.loadsImagesAutomatically = false
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE

                    val jsCode = """
                        (function() {
                            var html = document.documentElement ? document.documentElement.innerHTML : '';
                            var txt = document.body ? document.body.innerText : '';
                            if (!html || html.length < 300) return JSON.stringify({status: 'loading'});
                            if (txt.indexOf('подтвердите, что вы не робот') !== -1 || txt.indexOf('Access denied') !== -1) {
                                return JSON.stringify({status: 'antibot'});
                            }
                            var cardPrice = null;
                            var regPrice = null;
                            var mJsonCard = html.match(/"cardPrice"\s*:\s*"([0-9\s\u00A0\u2009\u202F]+)\s*₽"/);
                            if (mJsonCard) cardPrice = parseInt(mJsonCard[1].replace(/\D/g, ''), 10);
                            var mJsonReg = html.match(/"price"\s*:\s*"([0-9\s\u00A0\u2009\u202F]+)\s*₽"/);
                            if (mJsonReg) regPrice = parseInt(mJsonReg[1].replace(/\D/g, ''), 10);
                            if (!cardPrice) {
                                var m1 = html.match(/([0-9]{1,3}(?:[\s\u00A0\u2009\u202F][0-9]{3})+|[0-9]{3,6})[\s\u00A0\u2009\u202F]*₽[^₽]{0,160}С\s+банками/i);
                                if (m1) cardPrice = parseInt(m1[1].replace(/\D/g, ''), 10);
                            }
                            if (!regPrice || regPrice === cardPrice) {
                                var m2 = html.match(/([0-9]{1,3}(?:[\s\u00A0\u2009\u202F][0-9]{3})+|[0-9]{3,6})[\s\u00A0\u2009\u202F]*₽[^₽]{0,160}С\s+другими\s+банками/i);
                                if (m2) regPrice = parseInt(m2[1].replace(/\D/g, ''), 10);
                            }
                            if (!cardPrice || !regPrice) {
                                var allMatches = txt.match(/([0-9]{1,3}(?:[\s\u00A0\u2009\u202F][0-9]{3})+|[0-9]{3,6})[\s\u00A0\u2009\u202F]*₽/g);
                                if (allMatches && allMatches.length > 0) {
                                    var nums = [];
                                    for (var i = 0; i < Math.min(allMatches.length, 6); i++) {
                                        var v = parseInt(allMatches[i].replace(/\D/g, ''), 10);
                                        if (v >= 200 && v < 500000 && nums.indexOf(v) === -1) nums.push(v);
                                    }
                                    if (!cardPrice && nums.length > 0) cardPrice = nums[0];
                                    if (!regPrice && cardPrice) {
                                        for (var j = 0; j < nums.length; j++) {
                                            if (nums[j] > cardPrice && nums[j] < cardPrice * 1.45) {
                                                regPrice = nums[j];
                                                break;
                                            }
                                        }
                                    }
                                }
                            }
                            if (cardPrice || regPrice) {
                                return JSON.stringify({status: 'ok', card: cardPrice, reg: regPrice || cardPrice});
                            }
                            return JSON.stringify({status: 'empty'});
                        })();
                    """.trimIndent()

                    fun pollDom(attempt: Int) {
                        if (isFinished) return
                        webView.evaluateJavascript(jsCode) { rawResult ->
                            if (isFinished) return@evaluateJavascript
                            try {
                                val unquoted = JSONObject("{\"v\":$rawResult}").getString("v")
                                val json = JSONObject(unquoted)
                                when (json.optString("status")) {
                                    "ok" -> {
                                        val c = if (json.isNull("card")) null else json.optDouble("card").takeIf { it > 0 }
                                        val r = if (json.isNull("reg")) null else json.optDouble("reg").takeIf { it > 0 }
                                        cleanupAndResume(
                                            OzonStorefrontPrices(
                                                regularPrice = r ?: c,
                                                ozonCardPrice = c ?: r,
                                                debugInfo = "SKU: $sku | Без карты: " + (r?.toInt() ?: "—") + "₽ | OzonКарта: " + (c?.toInt() ?: "—") + "₽"
                                            )
                                        )
                                    }
                                    "antibot" -> {
                                        cleanupAndResume(OzonStorefrontPrices(null, null, "SKU: $sku | Антибот Ozon"))
                                    }
                                    else -> {
                                        if (attempt < 14) {
                                            handler.postDelayed({ pollDom(attempt + 1) }, 350L)
                                        } else {
                                            cleanupAndResume(OzonStorefrontPrices(null, null, "SKU: $sku | Цена не найдена"))
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                if (attempt < 14) {
                                    handler.postDelayed({ pollDom(attempt + 1) }, 350L)
                                } else {
                                    cleanupAndResume(OzonStorefrontPrices(null, null, "SKU: $sku | Ошибка JS"))
                                }
                            }
                        }
                    }

                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            handler.postDelayed({ pollDom(0) }, 350L)
                        }
                    }

                    cont.invokeOnCancellation {
                        cleanupAndResume(OzonStorefrontPrices(null, null, "Отменено"))
                    }

                    webView.loadUrl("https://www.ozon.ru/product/$sku/")
                }
            }
        } ?: OzonStorefrontPrices(null, null, "SKU: $sku | Таймаут 11с")
    }
}