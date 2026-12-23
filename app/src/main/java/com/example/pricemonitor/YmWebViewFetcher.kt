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
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

/** Страница товара на витрине Яндекс Маркета. */
data class YmPageRef(val offerId: String, val url: String)

data class YmWebViewResult(
    /** Цена, которую видит покупатель на витрине (с Яндекс Пэй, если так показана). */
    val price: Double?,
    val debugStatus: String
)

/**
 * Читает цену со страницы товара market.yandex.ru через скрытый WebView.
 * Best-effort: Маркет может показать капчу — тогда цена не определяется, причина попадает в диагностику.
 */
object YmWebViewFetcher {

    /** JS, читающий цену со страницы товара Маркета (используется и скрытой загрузкой, и экраном ручного считывания). */
    val EXTRACT_JS: String = """
(function() {
    try {
        var text = document.body ? document.body.innerText : '';
        var title = document.title || '';
        function toNum(t) { return parseFloat((t || '').replace(/[^0-9]/g, '')); }
        var price = null, src = '', suspect = 0;

        // все суммы на странице (нужны и для проверки, и для ручного выбора)
        var cands = [], seen = {}, cre = /([0-9]{1,3}(?:[\s\u2000-\u206F\u00AD\uFEFF][0-9]{3})+|[0-9]+)[\s\u2000-\u206F\u00AD\uFEFF]*₽/g, cm;
        while ((cm = cre.exec(text)) !== null && cands.length < 8) {
            var cv = toNum(cm[1]);
            if (cv >= 50 && !seen[cv]) {
                seen[cv] = true;
                cands.push({ v: cv, ctx: text.substring(Math.max(0, cm.index - 30), cm.index + cm[0].length + 30).replace(/\s+/g, ' ') });
            }
        }

        // «4 111 ₽ [Пэй] 11 800 ₽ −65%»: актуальная и зачёркнутая цена рядом со скидкой
        var re = /([0-9]{1,3}(?:[\s\u2000-\u206F\u00AD\uFEFF][0-9]{3})+|[0-9]+)[\s\u2000-\u206F\u00AD\uFEFF]*₽\s*(?:(?:Пэй|Pay|Плюс)\s*)?([0-9]{1,3}(?:[\s\u2000-\u206F\u00AD\uFEFF][0-9]{3})+|[0-9]+)[\s\u2000-\u206F\u00AD\uFEFF]*₽\s*[−\-–]\s*([0-9]+)\s*%/i;
        var m = text.match(re);
        if (m) {
            var a = toNum(m[1]), b = toNum(m[2]), pct = parseFloat(m[3]);
            var p = Math.min(a, b), o = Math.max(a, b);
            var expected = o * (1 - pct / 100);
            var tol = o * 0.012 + 2;   // процент скидки округлён до целого
            if (p > 0 && Math.abs(p - expected) <= tol) {
                price = p; src = 'price+old+pct';
            } else {
                // число «обрезалось» (потерялись цифры) — ищем среди сумм ту, что сходится со скидкой
                suspect = p;
                for (var ci = 0; ci < cands.length; ci++) {
                    if (Math.abs(cands[ci].v - expected) <= tol) { price = cands[ci].v; src = 'by-pct'; break; }
                }
            }
        }
        // «4 111 ₽ Пэй» — цена непосредственно перед подписью Пэй
        if (!price && !suspect) {
            var pm = text.match(/([0-9]{1,3}(?:[\s\u2000-\u206F\u00AD\uFEFF][0-9]{3})+|[0-9]+)[\s\u2000-\u206F\u00AD\uFEFF]*₽\s*(?:[•·\-–—]\s*)?(?:с\s+)?(?:Пэй|Pay)/i);
            if (pm) { var pv = toNum(pm[1]); if (pv > 0) { price = pv; src = 'pay-label'; } }
        }
        if (!price && !suspect) {
            var any = text.match(/([0-9]{1,3}(?:[\s\u2000-\u206F\u00AD\uFEFF][0-9]{3})+|[0-9]+)[\s\u2000-\u206F\u00AD\uFEFF]*₽/);
            if (any) {
                var v = toNum(any[1]);
                if (v > 50) { price = v; src = 'first'; }
            }
        }

        // «Артикул Маркета 103573936316» и адрес страницы — чтобы убедиться, что открыта нужная карточка
        var am = text.match(/Артикул\s+Маркета\s*[:\-]?\s*([0-9]{9,})/i);
        var article = am ? am[1] : '';
        var href = (typeof location !== 'undefined' && location.href) ? location.href : '';

        var blocked = /не\s+робот|captcha|подтвердите,?\s+что\s+запросы/i.test(text + ' ' + title);
        var i0 = text.indexOf('₽');
        var snippet = (i0 >= 0 ? text.substring(Math.max(0, i0 - 60), i0 + 200) : text.substring(0, 160))
            .replace(/\s+/g, ' ');
        var codes = '';
        if (i0 >= 0) {
            var pre = text.substring(Math.max(0, i0 - 8), i0);
            for (var k = 0; k < pre.length; k++) codes += pre.charCodeAt(k).toString(16) + ' ';
        }

        return JSON.stringify({ price: price || 0, title: title, src: src, suspect: suspect, blocked: blocked, snippet: snippet, codes: codes, cands: cands, article: article, href: href });
    } catch (e) {
        return JSON.stringify({ error: e.toString() });
    }
})();
    """.trimIndent()

    /** Адрес карточки по данным API (запасной вариант, если ссылка не задана вручную). */
    fun defaultUrl(modelId: Long?, sku: Long?): String = when {
        modelId != null && sku != null -> "https://market.yandex.ru/product/$modelId?sku=$sku"
        sku != null -> "https://market.yandex.ru/product/$sku?sku=$sku"
        else -> "https://market.yandex.ru/"
    }

    /** Номер карточки («Артикул Маркета») из адреса: …/card/название/103573936316?do-waremd5=… */
    fun extractCardId(url: String?): String? {
        val path = url?.substringBefore('?')?.substringBefore('#') ?: return null
        return Regex("/([0-9]{9,})(?=/|$)").findAll(path).lastOrNull()?.groupValues?.get(1)
    }

    /** Открыта ли на странице именно ожидаемая карточка (а не соседний вариант/другая карточка). */
    fun isRightCard(expectedId: String?, json: JSONObject): Boolean {
        if (expectedId == null) return true
        val article = json.optString("article", "")
        if (article.isNotEmpty()) return article == expectedId
        val href = json.optString("href", "")
        return href.isEmpty() || href.contains(expectedId)
    }

    /** Ссылка или «Артикул Маркета» (только цифры) -> адрес карточки. */
    fun normalizePageInput(input: String?): String? {
        val t = input?.trim().orEmpty()
        if (t.isEmpty()) return null
        return if (Regex("^[0-9]{6,}$").matches(t)) "https://market.yandex.ru/card/-/$t" else t
    }

    /** Разбор результата evaluateJavascript (JSON-строка внутри JSON-строки). */
    fun parseJsResult(raw: String?): JSONObject? = try {
        val cleaned = (JSONTokener(raw ?: "").nextValue() as? String)?.trim() ?: ""
        if (cleaned.startsWith("{")) JSONObject(cleaned) else null
    } catch (_: Exception) { null }

    suspend fun fetchPricesBatch(
        context: Context,
        pages: List<YmPageRef>,
        onProgress: ((current: Int, total: Int) -> Unit)? = null,
        /** Вызывается сразу по готовности каждой страницы. */
        onResult: (suspend (offerId: String, result: YmWebViewResult) -> Unit)? = null
    ): Map<String, YmWebViewResult> = coroutineScope {
        if (pages.isEmpty()) return@coroutineScope emptyMap()

        val results = mutableMapOf<String, YmWebViewResult>()
        val semaphore = Semaphore(1)
        var completed = 0
        val captchaHit = java.util.concurrent.atomic.AtomicBoolean(false)

        pages.map { page ->
            async(Dispatchers.Default) {
                semaphore.withPermit {
                    delay((500L..1200L).random())
                    val res = if (captchaHit.get()) {
                        YmWebViewResult(null, "Пропущено: Маркет уже показал капчу (кнопка «Считать цену с Маркета» в карточке товара)")
                    } else {
                        fetchSingle(context, page).also {
                            if (it.debugStatus.startsWith("Маркет показал капчу")) captchaHit.set(true)
                        }
                    }
                    synchronized(results) {
                        results[page.offerId] = res
                        completed++
                        onProgress?.invoke(completed, pages.size)
                    }
                    onResult?.invoke(page.offerId, res)
                }
            }
        }.awaitAll()

        results
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetchSingle(context: Context, page: YmPageRef): YmWebViewResult =
        withContext(Dispatchers.Main) {
            val result = withTimeoutOrNull(13000L) {
                suspendCancellableCoroutine<YmWebViewResult> { cont ->
                    val webView = WebView(context.applicationContext)
                    val handler = Handler(Looper.getMainLooper())
                    var isFinished = false

                    fun finish(res: YmWebViewResult) {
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
                        handler.post { finish(YmWebViewResult(null, "Отменено")) }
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


                    var attempts = 0
                    var lastSeen = 0.0
                    var stable = 0
                    val expectedId = extractCardId(page.url)
                    val pollRunnable = object : Runnable {
                        override fun run() {
                            if (isFinished) return
                            attempts++
                            webView.evaluateJavascript(EXTRACT_JS) { raw ->
                                if (isFinished) return@evaluateJavascript
                                try {
                                    val cleaned = try {
                                        (JSONTokener(raw ?: "").nextValue() as? String)?.trim() ?: ""
                                    } catch (_: Exception) { "" }
                                    if (cleaned.startsWith("{")) {
                                        val json = JSONObject(cleaned)
                                        val price = json.optDouble("price", 0.0).takeIf { it > 0 }
                                        val title = json.optString("title", "")
                                        val src = json.optString("src", "")
                                        val snippet = json.optString("snippet", "")

                                        if (json.optBoolean("blocked", false)) {
                                            finish(YmWebViewResult(null, "Маркет показал капчу/проверку ($title). Настройки → «Пройти проверку на сайтах»"))
                                            return@evaluateJavascript
                                        }
                                        if (!isRightCard(expectedId, json)) {
                                            stable = 0
                                            if (attempts >= 10) {
                                                finish(
                                                    YmWebViewResult(
                                                        null,
                                                        "Открылась другая карточка (артикул на странице: ${json.optString("article", "—")}, ожидался $expectedId). Проверьте ссылку."
                                                    )
                                                )
                                                return@evaluateJavascript
                                            }
                                        } else if (price != null && (src == "price+old+pct" || src == "pay-label" || src == "by-pct")) {
                                            // цена принимается, когда её значение не меняется в двух чтениях подряд
                                            if (price == lastSeen) stable++ else { lastSeen = price; stable = 1 }
                                            if (stable >= 2) {
                                                finish(
                                                    YmWebViewResult(
                                                        price,
                                                        "Витрина: ${price.toInt()}₽ [$src]\nКарточка: ${json.optString("article", "—")}\nТекст: $snippet\nКоды символов перед ₽: ${json.optString("codes", "")}"
                                                    )
                                                )
                                                return@evaluateJavascript
                                            }
                                        }
                                        if (attempts >= 20) {
                                            finish(YmWebViewResult(null, "Цена на странице не найдена ($title)\nТекст: $snippet"))
                                            return@evaluateJavascript
                                        }
                                    }
                                } catch (_: Exception) {}
                                if (attempts >= 20) {
                                    finish(YmWebViewResult(null, "Страница не отдала цену"))
                                    return@evaluateJavascript
                                }
                                handler.postDelayed(this, 400L)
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
                            handler.postDelayed(pollRunnable, 600L)
                        }
                    }

                    webView.loadUrl(page.url)
                }
            }
            result ?: YmWebViewResult(null, "Таймаут загрузки страницы Маркета")
        }
}
