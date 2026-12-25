package com.example.pricemonitor

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.navigation.NavController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONTokener
import kotlin.coroutines.resume

/** Карточка, найденная на странице Маркета. */
data class FoundCard(val id: String, val text: String, val href: String)

/** Результат сопоставления товаров каталога с найденными карточками. */
data class AutoLinkResult(
    val matched: Map<String, String>,      // артикул продавца -> ссылка на карточку
    val unmatched: List<String>,           // названия, для которых карточка не найдена
    val ambiguous: List<String>            // названия, для которых нашлось несколько похожих карточек
)

object YmAutoLink {
    /** Приведение названия к сравнимому виду: регистр, ё/е, кириллическая «х» и «×» -> «x», без кавычек и знаков. */
    fun normalize(s: String): String {
        var t = s.lowercase().replace('ё', 'е').replace('×', 'x').replace('х', 'x')
        t = t.replace(Regex("[\"'″”“«».,;:!?()\\[\\]]"), " ")
        return t.replace(Regex("\\s+"), " ").trim()
    }

    fun match(products: List<UnifiedProduct>, cards: Collection<FoundCard>): AutoLinkResult {
        val normCards = cards.map { it to normalize(it.text) }
        val matched = LinkedHashMap<String, FoundCard>()
        val unmatched = mutableListOf<String>()
        val ambiguous = mutableListOf<String>()

        for (p in products) {
            val n = normalize(p.name)
            if (n.length < 10) { unmatched.add(p.name); continue }
            val cands = normCards.filter { it.second.contains(n) }.sortedBy { it.second.length }
            if (cands.isEmpty()) { unmatched.add(p.name); continue }
            val best = cands.first()
            val close = cands.drop(1).filter { it.first.id != best.first.id && it.second.length <= best.second.length + 12 }
            if (close.isNotEmpty()) ambiguous.add(p.name) else matched[p.vendorCode] = best.first
        }

        // одна карточка не может принадлежать двум товарам
        val byId = matched.entries.groupBy { it.value.id }
        val dupCodes = byId.values.filter { it.size > 1 }.flatten().map { it.key }.toSet()
        dupCodes.forEach { code ->
            matched.remove(code)
            products.firstOrNull { it.vendorCode == code }?.let { ambiguous.add(it.name) }
        }
        return AutoLinkResult(matched.mapValues { it.value.href }, unmatched, ambiguous)
    }
}

private val COLLECT_JS = """
(function () {
  try {
    var best = {};
    var links = document.querySelectorAll('a[href]');
    for (var i = 0; i < links.length; i++) {
      var a = links[i];
      var href = a.href || '';
      var path = href.split('?')[0];
      var id = null;
      var m = path.match(/\/card\/[^\/]+\/([0-9]{9,})/);
      if (m) id = m[1];
      if (!id) { var s = href.match(/[?&]sku=([0-9]{9,})/); if (s) id = s[1]; }
      if (!id) continue;
      var t = (a.innerText || a.getAttribute('aria-label') || a.title || '').replace(/\s+/g, ' ').trim();
      if (!t) { var img = a.querySelector('img'); if (img && img.alt) t = img.alt; }
      if (!best[id] || t.length > best[id].t.length) best[id] = { id: id, t: t, h: href };
    }
    var out = [];
    for (var k in best) out.push(best[k]);
    return JSON.stringify(out);
  } catch (e) { return JSON.stringify([]); }
})();
""".trimIndent()

private suspend fun WebView.evalJs(js: String): String? = suspendCancellableCoroutine { cont ->
    evaluateJavascript(js) { cont.resume(it) }
}

private fun parseCards(raw: String?): List<FoundCard> = try {
    val str = (JSONTokener(raw ?: "").nextValue() as? String) ?: "[]"
    val arr = JSONArray(str)
    (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        FoundCard(o.optString("id"), o.optString("t"), o.optString("h"))
    }
} catch (_: Exception) { emptyList() }

/**
 * Автопоиск карточек Маркета: на открытой странице (магазин продавца или результаты поиска с вашими товарами)
 * приложение прокручивает список, собирает ссылки на карточки и подбирает каждому товару карточку по названию.
 * Привязываются только однозначные совпадения и только товары без заданной карточки.
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YmAutoLinkScreen(navController: NavController, repository: PriceRepository) {
    val scope = rememberCoroutineScope()
    var status by remember {
        mutableStateOf(
            "1) Откройте страницу вашего магазина на Маркете: нажмите на название магазина на карточке любого вашего товара " +
                "(или найдите свои товары через поиск Маркета).\n2) Пройдите проверку, если она появится.\n3) Нажмите «Собрать и привязать»."
        )
    }
    var running by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf("") }
    val holder = remember { arrayOfNulls<WebView>(1) }

    DisposableEffect(Unit) {
        onDispose {
            CookieManager.getInstance().flush()
            holder[0]?.let {
                it.stopLoading()
                it.destroy()
            }
            holder[0] = null
        }
    }

    fun run() {
        val webView = holder[0] ?: return
        if (running) return
        running = true
        report = ""
        scope.launch {
            val found = LinkedHashMap<String, FoundCard>()
            var noGrowth = 0
            for (step in 1..60) {
                val before = found.size
                parseCards(webView.evalJs(COLLECT_JS)).forEach { c ->
                    val prev = found[c.id]
                    if (prev == null || c.text.length > prev.text.length) found[c.id] = c
                }
                status = "Собрано карточек: ${found.size} (прокрутка $step)…"
                if (found.size == before) noGrowth++ else noGrowth = 0
                if (noGrowth >= 4) break
                webView.evalJs("window.scrollBy(0, Math.max(1200, window.innerHeight * 1.2)); 0")
                delay(900)
            }

            if (found.isEmpty()) {
                status = "Карточки на странице не найдены. Откройте страницу магазина или результаты поиска со своими товарами и повторите."
                running = false
                return@launch
            }

            val products = repository.getAllProductsSnapshot()
            val withoutUrl = products.filter { it.ymPageUrl.isNullOrBlank() }
            val res = YmAutoLink.match(withoutUrl, found.values)
            repository.applyYmLinks(res.matched)

            status = "Готово. Карточек на странице: ${found.size}. Привязано товаров: ${res.matched.size}."
            report = buildString {
                if (res.ambiguous.isNotEmpty()) {
                    append("Неоднозначно (привяжите вручную):\n")
                    res.ambiguous.take(15).forEach { append("• ").append(it).append('\n') }
                }
                if (res.unmatched.isNotEmpty()) {
                    append("Не найдено на этой странице:\n")
                    res.unmatched.take(15).forEach { append("• ").append(it).append('\n') }
                }
                if (res.ambiguous.isEmpty() && res.unmatched.isEmpty()) append("Все товары без ссылки привязаны.")
            }
            running = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Автопоиск карточек Маркета") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BrandBlue,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White
                ),
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, "Назад")
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            Text(
                text = status,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { run() },
                    enabled = !running,
                    colors = ButtonDefaults.buttonColors(containerColor = BrandBlue)
                ) { Text(if (running) "Идёт сбор…" else "Собрать и привязать") }
                OutlinedButton(onClick = { holder[0]?.loadUrl("https://market.yandex.ru/") }) { Text("Главная Маркета") }
            }
            if (report.isNotEmpty()) {
                Text(
                    text = report,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 160.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp)
                )
            }
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webViewClient = WebViewClient()
                        holder[0] = this
                        loadUrl("https://market.yandex.ru/")
                    }
                },
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
        }
    }
}
