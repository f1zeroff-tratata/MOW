package com.example.pricemonitor

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.navigation.NavController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class PriceCandidate(val value: Double, val context: String)

/**
 * Открывает карточку товара на market.yandex.ru (по ссылке / Артикулу Маркета, заданным для товара)
 * в видимом окне. Если Маркет просит проверку — её проходит пользователь. Цена считывается только
 * когда открыта именно нужная карточка и значение не меняется несколько чтений подряд.
 * Если разметка страницы незнакома, показываются найденные суммы — нужную можно выбрать вручную.
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YmCaptureScreen(navController: NavController, repository: PriceRepository, vendorCode: String) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var urlLoaded by remember { mutableStateOf(false) }
    var startUrl by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("Загружаю страницу Маркета…") }
    var saved by remember { mutableStateOf(false) }
    var attempts by remember { mutableStateOf(0) }
    var lastPrice by remember { mutableStateOf(0.0) }
    var stable by remember { mutableStateOf(0) }
    var candidates by remember { mutableStateOf<List<PriceCandidate>>(emptyList()) }
    val holder = remember { arrayOfNulls<WebView>(1) }

    // Адрес берём только заданный пользователем: ссылка из API ведёт на общую страницу вариантов
    // (одинаковая цена для всех размеров) — по ней нельзя определить цену конкретного товара.
    LaunchedEffect(vendorCode) {
        startUrl = repository.getYmSavedUrl(vendorCode)
        urlLoaded = true
    }
    val expectedId = YmWebViewFetcher.extractCardId(startUrl)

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

    fun savePrice(price: Double) {
        if (saved) return
        saved = true
        status = "Цена с витрины сохранена: ${price.toInt()} ₽. Можно вернуться назад."
        scope.launch {
            repository.saveYmStorefrontPrice(vendorCode, price)
            Toast.makeText(context, "Витрина Маркета: ${price.toInt()} ₽ сохранена", Toast.LENGTH_LONG).show()
        }
    }

    // Периодически читаем цену со страницы, пока она не будет найдена
    LaunchedEffect(startUrl) {
        if (startUrl == null) return@LaunchedEffect
        while (!saved) {
            delay(900)
            val webView = holder[0] ?: continue
            webView.evaluateJavascript(YmWebViewFetcher.EXTRACT_JS) { raw ->
                val json = YmWebViewFetcher.parseJsResult(raw) ?: return@evaluateJavascript
                if (saved) return@evaluateJavascript
                attempts++
                val price = json.optDouble("price", 0.0)
                val src = json.optString("src", "")

                val list = mutableListOf<PriceCandidate>()
                json.optJSONArray("cands")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        list.add(PriceCandidate(o.optDouble("v", 0.0), o.optString("ctx", "")))
                    }
                }

                if (json.optBoolean("blocked", false)) {
                    candidates = emptyList()
                    stable = 0
                    status = "Маркет просит проверку — пройдите её в окне ниже."
                } else if (!YmWebViewFetcher.isRightCard(expectedId, json)) {
                    candidates = emptyList()
                    stable = 0
                    status = "Открыта другая карточка (артикул на странице: ${json.optString("article", "—")}, нужен $expectedId). " +
                        "Проверьте ссылку или Артикул Маркета товара."
                } else if (price > 0 && (src == "price+old+pct" || src == "pay-label" || src == "by-pct")) {
                    candidates = list
                    // сохраняем, когда значение держится несколько чтений подряд (страница дорисована)
                    if (price == lastPrice) stable++ else { lastPrice = price; stable = 1 }
                    if (stable >= 3) {
                        savePrice(price)
                    } else {
                        status = "Считываю цену: ${price.toInt()} ₽ …"
                    }
                } else if (attempts >= 6 && list.isNotEmpty()) {
                    candidates = list
                    stable = 0
                    status = "Не удалось определить цену автоматически. Нажмите на нужную сумму (цена с Пэй / картой):"
                } else {
                    stable = 0
                    status = "Жду цену на странице… (дождитесь полной загрузки карточки)"
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Маркет: $vendorCode") },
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
            val url = startUrl
            if (urlLoaded && url == null) {
                Text(
                    text = "Для этого товара не задана карточка Маркета. Вернитесь назад и вставьте ссылку на карточку или её Артикул Маркета " +
                        "(например 103573936316) — у каждого размера он свой.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth().padding(12.dp)
                )
            } else {
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
            if (!saved && attempts >= 6 && candidates.isNotEmpty() && stable < 3 &&
                status.startsWith("Не удалось определить")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 190.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp)
                ) {
                    candidates.forEach { c ->
                        OutlinedButton(
                            onClick = { savePrice(c.value) },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("${c.value.toInt()} ₽ — …${c.context}…", maxLines = 1) }
                    }
                }
            }
            if (url != null) {
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webViewClient = WebViewClient()
                            holder[0] = this
                            loadUrl(url)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
        }
    }
}
