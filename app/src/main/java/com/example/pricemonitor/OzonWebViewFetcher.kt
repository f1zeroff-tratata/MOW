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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

data class OzonStorefrontPrices(
    val sitePrice: Double?,
    val cardPrice: Double?,
    val debugInfo: String
)

object OzonWebViewFetcher {

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetchPricesBatch(
        context: Context,
        skus: List<Long>,
        onProgress: ((String) -> Unit)? = null
    ): Map<Long, OzonStorefrontPrices> {
        if (skus.isEmpty()) return emptyMap()

        onProgress?.invoke("Запуск сессии Ozon (WebView fetch)...")

        val resultMap = withTimeoutOrNull(35000L) {
            suspendCancellableCoroutine<Map<Long, OzonStorefrontPrices>> { continuation ->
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

                        var isFinished = false
                        var fetchStarted = false
                        val handler = Handler(Looper.getMainLooper())

                        fun finishWith(map: Map<Long, OzonStorefrontPrices>) {
                            if (!isFinished && continuation.isActive) {
                                isFinished = true
                                try {
                                    webView.stopLoading()
                                    webView.destroy()
                                } catch (_: Exception) {}
                                continuation.resume(map)
                            }
                        }

                        val skusJsonArray = JSONArray(skus).toString()

                        fun pollResults(attempt: Int) {
                            if (isFinished) return
                            webView.evaluateJavascript("window.__mowDone ? JSON.stringify(window.__mowResults) : 'PENDING'") { raw ->
                                try {
                                    var clean = raw ?: ""
                                    if (clean.startsWith("\"") && clean.endsWith("\"") && clean.length >= 2) {
                                        clean = clean.substring(1, clean.length - 1)
                                            .replace("\\\"", "\"")
                                            .replace("\\\\", "\\")
                                    }
                                    if (clean != "PENDING" && clean.startsWith("{")) {
                                        val resObj = JSONObject(clean)
                                        val parsedMap = mutableMapOf<Long, OzonStorefrontPrices>()
                                        for (sku in skus) {
                                            val item = resObj.optJSONObject(sku.toString())
                                            if (item != null) {
                                                val status = item.optString("status")
                                                if (status == "ok") {
                                                    val cPrice = item.optString("cardPrice").toDoubleOrNull()
                                                    val sPrice = item.optString("sitePrice").toDoubleOrNull() ?: cPrice
                                                    val sStr = sPrice?.toInt()?.toString() ?: "—"
                                                    val cStr = cPrice?.toInt()?.toString() ?: "—"
                                                    parsedMap[sku] = OzonStorefrontPrices(
                                                        sitePrice = sPrice,
                                                        cardPrice = cPrice ?: sPrice,
                                                        debugInfo = "WebView Fetch OK | Сайт: " + sStr + "₽ | OzonКарта: " + cStr + "₽"
                                                    )
                                                } else {
                                                    parsedMap[sku] = OzonStorefrontPrices(
                                                        null, null,
                                                        "WebView Fetch: " + item.optString("msg", "ошибка")
                                                    )
                                                }
                                            }
                                        }
                                        finishWith(parsedMap)
                                    } else if (attempt < 25) {
                                        handler.postDelayed({ pollResults(attempt + 1) }, 800L)
                                    } else {
                                        finishWith(skus.associateWith {
                                            OzonStorefrontPrices(null, null, "Таймаут пакетного fetch Ozon")
                                        })
                                    }
                                } catch (e: Exception) {
                                    if (attempt < 25) {
                                        handler.postDelayed({ pollResults(attempt + 1) }, 800L)
                                    } else {
                                        finishWith(skus.associateWith {
                                            OzonStorefrontPrices(null, null, "Ошибка разбора fetch: " + e.message)
                                        })
                                    }
                                }
                            }
                        }

                        fun startInPageBatchFetch() {
                            if (fetchStarted || isFinished) return
                            fetchStarted = true
                            onProgress?.invoke("Чтение цен Ozon (" + skus.size + " шт.)...")

                            val jsBatch = """
                                (function() {
                                    window.__mowDone = false;
                                    window.__mowResults = {};
                                    var skus = $skusJsonArray;
                                    
                                    function parseJsonText(raw) {
                                        var clean = raw.replace(/\\"/g, '"')
                                            .replace(/\\u00A0/g, ' ')
                                            .replace(/\\u2009/g, ' ')
                                            .replace(/\\u202F/g, ' ')
                                            .replace(/[\u00A0\u2009\u202F]/g, ' ');
                                        
                                        var mCard = clean.match(/"cardPrice"\s*:\s*"([0-9\s]{2,10})/);
                                        var mPrice = clean.match(/"price"\s*:\s*"([0-9\s]{2,10})/);
                                        
                                        var cardPrice = mCard ? mCard[1].replace(/[^0-9]/g, '') : '';
                                        var sitePrice = mPrice ? mPrice[1].replace(/[^0-9]/g, '') : '';
                                        
                                        if (cardPrice || sitePrice) {
                                            return { status: 'ok', cardPrice: cardPrice, sitePrice: sitePrice };
                                        }
                                        return { status: 'err', msg: 'Поля цен не найдены (len=' + raw.length + ')' };
                                    }
                                    
                                    async function runAll() {
                                        var batchSize = 4;
                                        for (var i = 0; i < skus.length; i += batchSize) {
                                            var chunk = skus.slice(i, i + batchSize);
                                            await Promise.all(chunk.map(async function(sku) {
                                                try {
                                                    var resp = await fetch('/api/entrypoint-api.bx/page/json/v2?url=%2Fproduct%2F' + sku + '%2F', {
                                                        credentials: 'include',
                                                        headers: {
                                                            'Accept': 'application/json',
                                                            'x-o3-app-name': 'dweb_client'
                                                        }
                                                    });
                                                    if (!resp.ok) {
                                                        window.__mowResults[sku] = { status: 'err', msg: 'HTTP ' + resp.status };
                                                        return;
                                                    }
                                                    var txt = await resp.text();
                                                    window.__mowResults[sku] = parseJsonText(txt);
                                                } catch (e) {
                                                    window.__mowResults[sku] = { status: 'err', msg: String(e) };
                                                }
                                            }));
                                        }
                                        window.__mowDone = true;
                                    }
                                    runAll();
                                })();
                            """.trimIndent()

                            webView.evaluateJavascript(jsBatch, null)
                            handler.postDelayed({ pollResults(1) }, 1000L)
                        }

                        webView.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                return false
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                handler.postDelayed({ startInPageBatchFetch() }, 2000L)
                            }
                        }

                        webView.loadUrl("https://www.ozon.ru/")
                    } catch (e: Exception) {
                        if (continuation.isActive) {
                            continuation.resume(skus.associateWith {
                                OzonStorefrontPrices(null, null, "Сбой WebView: " + e.message)
                            })
                        }
                    }
                }
            }
        }

        return resultMap ?: skus.associateWith {
            OzonStorefrontPrices(null, null, "Общий таймаут WebView (35 сек)")
        }
    }
}
