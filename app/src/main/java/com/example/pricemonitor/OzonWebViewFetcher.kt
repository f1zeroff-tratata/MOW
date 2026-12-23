package com.example.pricemonitor

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
        onProgress: ((current: Int, total: Int, sku: Long) -> Unit)? = null,
        /** Вызывается сразу по готовности каждой страницы — результат можно сохранять по мере поступления. */
        onResult: (suspend (sku: Long, result: OzonWebViewResult) -> Unit)? = null
    ): Map<Long, OzonWebViewResult> = coroutineScope {
        if (skuList.isEmpty()) return@coroutineScope emptyMap()

        val results = mutableMapOf<Long, OzonWebViewResult>()
        val semaphore = Semaphore(2)
        var completed = 0

        val jobs = skuList.map { sku ->
            async(Dispatchers.Default) {
                semaphore.withPermit {
                    // небольшая случайная пауза: частые одновременные загрузки провоцируют антибот
                    delay((150L..500L).random())
                    val res = fetchSingleSku(context, sku)
                    synchronized(results) {
                        results[sku] = res
                        completed++
                        onProgress?.invoke(completed, skuList.size, sku)
                    }
                    if (res.sitePrice != null || res.cardPrice != null) onResult?.invoke(sku, res)
                }
            }
        }
        jobs.awaitAll()

        // Докачка один раз — только для «пустых» страниц. Если Ozon не пускает (антибот), повтор бессмыслен.
        val failedSkus = skuList.filter { sku ->
            val r = results[sku]
            r != null && r.sitePrice == null && r.cardPrice == null && !r.debugStatus.contains("не пускает")
        }
        if (failedSkus.isNotEmpty()) {
            val retrySemaphore = Semaphore(1)
            failedSkus.map { sku ->
                async(Dispatchers.Default) {
                    retrySemaphore.withPermit {
                        delay((500L..1000L).random())
                        val retryRes = fetchSingleSku(context, sku)
                        if (retryRes.sitePrice != null || retryRes.cardPrice != null) {
                            synchronized(results) { results[sku] = retryRes }
                        }
                        onResult?.invoke(sku, retryRes)
                    }
                }
            }.awaitAll()
        }
        // Результаты неудачных страниц тоже передаём (чтобы записать причину в диагностику)
        for (sku in skuList) {
            val r = results[sku]
            if (r != null && r.sitePrice == null && r.cardPrice == null && r.debugStatus.contains("не пускает")) {
                onResult?.invoke(sku, r)
            }
        }

        results
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetchSingleSku(context: Context, sku: Long): OzonWebViewResult =
        withContext(Dispatchers.Main) {
            val result = withTimeoutOrNull(11000L) {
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

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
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

                                function toNum(t) { return parseFloat((t || '').replace(/[^0-9]/g, '')); }
                                var src = [];

                                // все суммы «N ₽» в куске текста
                                function pricesIn(str) {
                                    var out = [], re = /([0-9]{1,3}(?:[\u00A0\u2009\u202F ][0-9]{3})+|[0-9]+)\s*₽/g, m;
                                    while ((m = re.exec(str)) !== null) {
                                        var v = toNum(m[1]);
                                        if (v > 0) out.push(v);
                                    }
                                    return out;
                                }

                                // Подписи: «С банками…» / «С Ozon Картой» — цена по карте Ozon;
                                // «С другими банками» / «без Ozon Карты» — обычная цена.
                                var labels = [];
                                var mc = /С\s+(?:банками|Ozon\s*Картой|картой\s+Ozon)/i.exec(text);
                                if (mc) labels.push({ k: 'card', i: mc.index, e: mc.index + mc[0].length });
                                var ms = /(?:С\s+другими\s+банками|без\s+Ozon\s*Карты|с\s+другой\s+картой)/i.exec(text);
                                if (ms) labels.push({ k: 'site', i: ms.index, e: ms.index + ms[0].length });
                                labels.sort(function (a, b) { return a.i - b.i; });

                                for (var li = 0; li < labels.length; li++) {
                                    var L = labels[li];
                                    var from = Math.max(li > 0 ? labels[li - 1].e : 0, L.i - 80);
                                    var ps = pricesIn(text.substring(from, L.i));
                                    if (!ps.length) {
                                        // цена может стоять после подписи
                                        var to = li + 1 < labels.length ? labels[li + 1].i : L.e + 50;
                                        ps = pricesIn(text.substring(L.e, Math.min(to, L.e + 50)));
                                    }
                                    if (ps.length) {
                                        // рядом с подписью стоят актуальная и зачёркнутая цена — актуальная меньше
                                        var v = Math.min.apply(null, ps);
                                        if (L.k === 'card') cardPrice = v; else sitePrice = v;
                                        src.push(L.k + ':label');
                                    }
                                }
                                // цена по карте не может быть выше обычной
                                if (cardPrice && sitePrice && cardPrice > sitePrice) {
                                    var tmp = cardPrice; cardPrice = sitePrice; sitePrice = tmp;
                                    src.push('swapped');
                                }

                                // Запасной вариант: первая цена на странице считается ценой покупателя
                                if (!cardPrice && !sitePrice) {
                                    var all = pricesIn(text);
                                    for (var ai = 0; ai < all.length; ai++) {
                                        if (all[ai] > 50) { cardPrice = all[ai]; src.push('card:first'); break; }
                                    }
                                }

                                // Микроразметка — только если цену «без карты» не нашли в тексте
                                if (!sitePrice) {
                                    var schemaRegex = /"price"\s*:\s*"(\d+)"\s*,\s*"priceCurrency"\s*:\s*"RUB"\s*,\s*"sku"\s*:\s*"$sku"/;
                                    var schemaMatch = html.match(schemaRegex);
                                    if (!schemaMatch) {
                                        var altRegex = /"sku"\s*:\s*"$sku"[\s\S]{0,200}?"price"\s*:\s*"(\d+)"/;
                                        schemaMatch = html.match(altRegex);
                                    }
                                    if (schemaMatch) { sitePrice = parseFloat(schemaMatch[1]); src.push('site:schema'); }
                                }

                                var i0 = text.indexOf('₽');
                                var snippet = (i0 >= 0 ? text.substring(Math.max(0, i0 - 60), i0 + 220) : text.substring(0, 160))
                                    .replace(/\s+/g, ' ');

                                return JSON.stringify({
                                    sitePrice: sitePrice || 0,
                                    cardPrice: cardPrice || 0,
                                    title: document.title || '',
                                    src: src.join(','),
                                    snippet: snippet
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
                                                    debugStatus = "SKU $sku: Сайт=${finalSite?.toInt()}₽ | OzonКарта=${finalCard?.toInt()}₽ [${json.optString("src", "")}]\nТекст: ${json.optString("snippet", "")}"
                                                )
                                            )
                                            return@evaluateJavascript
                                        }
                                        val blockedTitle = title.contains("нет соединения", true) ||
                                            title.contains("доступ ограничен", true) ||
                                            title.contains("antibot", true)
                                        if (blockedTitle && attempts >= 5) {
                                            finish(OzonWebViewResult(null, null, "SKU $sku: Ozon не пускает скрытый браузер («$title»). Настройки → «Пройти проверку на сайтах»"))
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
                        // Картинки, шрифты и видео для чтения цены не нужны — не грузим (страница открывается быстрее).
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val uri = request?.url ?: return null
                            val path = uri.path?.lowercase() ?: ""
                            val host = uri.host?.lowercase() ?: ""
                            val heavy = listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".avif", ".svg", ".ico",
                                ".woff", ".woff2", ".ttf", ".otf", ".mp4", ".webm", ".m3u8").any { path.endsWith(it) }
                            val tracker = host.endsWith("mc.yandex.ru") || host.endsWith("google-analytics.com") ||
                                host.endsWith("googletagmanager.com") || host.endsWith("top-fwz1.mail.ru")
                            if (heavy || tracker) {
                                return WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
                            }
                            return null
                        }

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
