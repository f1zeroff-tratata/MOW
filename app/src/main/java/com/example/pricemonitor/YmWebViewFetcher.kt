package com.example.pricemonitor

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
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
        var price = null, src = '';

        // «4 111 ₽ [Пэй] 11 800 ₽ −65%»: актуальная и зачёркнутая цена рядом со скидкой
        var re = /([0-9]{1,3}(?:[\u00A0\u2009\u202F ][0-9]{3})+|[0-9]+)\s*₽\s*(?:(?:Пэй|Pay|Плюс)\s*)?([0-9]{1,3}(?:[\u00A0\u2009\u202F ][0-9]{3})+|[0-9]+)\s*₽\s*[−\-–]\s*[0-9]+\s*%/i;
        var m = text.match(re);
        if (m) {
            var a = toNum(m[1]), b = toNum(m[2]);
            if (a > 0 && b > 0) { price = Math.min(a, b); src = 'price+old+pct'; }
        }
        // «4 111 ₽ Пэй» — цена непосредственно перед подписью Пэй
        if (!price) {
            var pm = text.match(/([0-9]{1,3}(?:[\u00A0\u2009\u202F ][0-9]{3})+|[0-9]+)\s*₽\s*(?:[•·\-–—]\s*)?(?:с\s+)?(?:Пэй|Pay)/i);
            if (pm) { var pv = toNum(pm[1]); if (pv > 0) { price = pv; src = 'pay-label'; } }
        }
        if (!price) {
            var any = text.match(/([0-9]{1,3}(?:[\u00A0\u2009\u202F ][0-9]{3})+|[0-9]+)\s*₽/);
            if (any) {
                var v = toNum(any[1]);
                if (v > 50) { price = v; src = 'first'; }
            }
        }

        // все суммы на странице — чтобы пользователь мог выбрать нужную вручную
        var cands = [], seen = {}, cre = /([0-9]{1,3}(?:[\u00A0\u2009\u202F ][0-9]{3})+|[0-9]+)\s*₽/g, cm;
        while ((cm = cre.exec(text)) !== null && cands.length < 8) {
            var cv = toNum(cm[1]);
            if (cv >= 50 && !seen[cv]) {
                seen[cv] = true;
                cands.push({ v: cv, ctx: text.substring(Math.max(0, cm.index - 30), cm.index + cm[0].length + 30).replace(/\s+/g, ' ') });
            }
        }

        var blocked = /не\s+робот|captcha|подтвердите,?\s+что\s+запросы/i.test(text + ' ' + title);
        var i0 = text.indexOf('₽');
        var snippet = (i0 >= 0 ? text.substring(Math.max(0, i0 - 60), i0 + 200) : text.substring(0, 160))
            .replace(/\s+/g, ' ');

        return JSON.stringify({ price: price || 0, title: title, src: src, blocked: blocked, snippet: snippet, cands: cands });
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
        onProgress: ((current: Int, total: Int) -> Unit)? = null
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
                }
            }
        }.awaitAll()

        results
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetchSingle(context: Context, page: YmPageRef): YmWebViewResult =
        withContext(Dispatchers.Main) {
            val result = withTimeoutOrNull(16000L) {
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
                                        if (price != null && (src == "price+old+pct" || src == "pay-label")) {
                                            finish(
                                                YmWebViewResult(
                                                    price,
                                                    "Витрина: ${price.toInt()}₽ [$src]\nТекст: $snippet"
                                                )
                                            )
                                            return@evaluateJavascript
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
