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
import org.json.JSONObject
import kotlin.coroutines.resume

data class OzonStorefrontPrices(
    val sitePrice: Double?,
    val cardPrice: Double?,
    val debugInfo: String
)

object OzonWebViewFetcher {

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetchPriceForSku(context: Context, sku: Long): OzonStorefrontPrices {
        return withTimeoutOrNull(18000L) {
            suspendCancellableCoroutine { continuation ->
                Handler(Looper.getMainLooper()).post {
                    try {
                        val webView = WebView(context.applicationContext)
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

                        webView.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            loadsImagesAutomatically = false
                            blockNetworkImage = true
                            cacheMode = WebSettings.LOAD_DEFAULT
                            userAgentString = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"
                        }

                        var isFinished = false
                        val handler = Handler(Looper.getMainLooper())

                        fun finishWith(result: OzonStorefrontPrices) {
                            if (!isFinished && continuation.isActive) {
                                isFinished = true
                                try {
                                    webView.stopLoading()
                                    webView.destroy()
                                } catch (_: Exception) {}
                                continuation.resume(result)
                            }
                        }

                        fun extractPricesFromDom(attempt: Int) {
                            if (isFinished) return
                            val jsCode = """
                                (function() {
                                    var bodyText = document.body ? document.body.innerText : '';
                                    if (!bodyText || bodyText.length < 150) return JSON.stringify({status: 'loading'});
                                    
                                    var cardPrice = null;
                                    var sitePrice = null;
                                    
                                    var mCard = bodyText.match(/([0-9\s\u00A0\u2009]{2,9})\s*₽\s*(?:c|с)\s*Ozon\s*Карт/i) 
                                             || bodyText.match(/([0-9\s\u00A0\u2009]{2,9})\s*₽\s*С\s*банками\s*Ozon/i);
                                    if (mCard) cardPrice = mCard[1].replace(/[^0-9]/g, '');
                                    
                                    var mOther = bodyText.match(/([0-9\s\u00A0\u2009]{2,9})\s*₽\s*С\s*другими\s*банками/i)
                                              || bodyText.match(/([0-9\s\u00A0\u2009]{2,9})\s*₽\s*без\s*Ozon\s*Карты/i);
                                    if (mOther) sitePrice = mOther[1].replace(/[^0-9]/g, '');
                                    
                                    if (!sitePrice && !cardPrice) {
                                        var allPrices = [];
                                        var regex = /([0-9\s\u00A0\u2009]{2,9})\s*₽/g;
                                        var match;
                                        while ((match = regex.exec(bodyText)) !== null) {
                                            var val = parseInt(match[1].replace(/[^0-9]/g, ''), 10);
                                            if (val > 50 && val < 500000) allPrices.push(val);
                                        }
                                        if (allPrices.length > 0) {
                                            cardPrice = allPrices[0].toString();
                                            sitePrice = (allPrices.length > 1 ? allPrices[1] : allPrices[0]).toString();
                                        }
                                    }
                                    
                                    return JSON.stringify({
                                        status: (cardPrice || sitePrice) ? 'ok' : 'no_prices',
                                        cardPrice: cardPrice,
                                        sitePrice: sitePrice,
                                        title: document.title || ''
                                    });
                                })();
                            """.trimIndent()

                            webView.evaluateJavascript(jsCode) { rawResult ->
                                try {
                                    var cleanJson = rawResult ?: ""
                                    if (cleanJson.startsWith("\"") && cleanJson.endsWith("\"") && cleanJson.length >= 2) {
                                        cleanJson = cleanJson.substring(1, cleanJson.length - 1)
                                            .replace("\\\"", "\"")
                                            .replace("\\\\", "\\")
                                    }
                                    val obj = JSONObject(cleanJson)
                                    val status = obj.optString("status")
                                    if (status == "ok") {
                                        val cPrice = obj.optString("cardPrice").toDoubleOrNull()
                                        val sPrice = obj.optString("sitePrice").toDoubleOrNull() ?: cPrice
                                        val sStr = sPrice?.toInt()?.toString() ?: "—"
                                        val cStr = cPrice?.toInt()?.toString() ?: "—"
                                        finishWith(
                                            OzonStorefrontPrices(
                                                sitePrice = sPrice,
                                                cardPrice = cPrice ?: sPrice,
                                                debugInfo = "WebView OK | Сайт: " + sStr + "₽ | OzonКарта: " + cStr + "₽"
                                            )
                                        )
                                    } else if (attempt < 5) {
                                        handler.postDelayed({ extractPricesFromDom(attempt + 1) }, 1500L)
                                    } else {
                                        val title = obj.optString("title")
                                        finishWith(OzonStorefrontPrices(null, null, "WebView: цены не найдены (title: $title)"))
                                    }
                                } catch (e: Exception) {
                                    if (attempt < 5) {
                                        handler.postDelayed({ extractPricesFromDom(attempt + 1) }, 1500L)
                                    } else {
                                        finishWith(OzonStorefrontPrices(null, null, "WebView ошибка разбора: " + e.message))
                                    }
                                }
                            }
                        }

                        webView.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                return false
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                handler.postDelayed({ extractPricesFromDom(1) }, 1800L)
                            }
                        }

                        webView.loadUrl("https://www.ozon.ru/product/$sku/")
                    } catch (e: Exception) {
                        if (continuation.isActive) {
                            continuation.resume(OzonStorefrontPrices(null, null, "WebView сбой: " + e.message))
                        }
                    }
                }
            }
        } ?: OzonStorefrontPrices(null, null, "WebView таймаут (18 сек)")
    }
}
