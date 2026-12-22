package com.example.pricemonitor

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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

/**
 * Открывает карточку товара на market.yandex.ru в видимом окне. Если Маркет просит пройти проверку —
 * её проходит пользователь; цена с витрины считывается автоматически и сохраняется в товар.
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YmCaptureScreen(navController: NavController, repository: PriceRepository, vendorCode: String) {
    val products by repository.productsFlow.collectAsState(initial = emptyList())
    val product = products.find { it.vendorCode == vendorCode }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var status by remember { mutableStateOf("Загружаю страницу Маркета…") }
    var saved by remember { mutableStateOf(false) }
    val holder = remember { arrayOfNulls<WebView>(1) }

    val startUrl = product?.ymPageUrl?.takeIf { it.isNotBlank() }
        ?: YmWebViewFetcher.defaultUrl(product?.ymModelId, product?.ymMarketSku)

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

    // Периодически пытаемся прочитать цену со страницы, пока она не будет найдена
    LaunchedEffect(Unit) {
        while (!saved) {
            delay(900)
            val webView = holder[0] ?: continue
            webView.evaluateJavascript(YmWebViewFetcher.EXTRACT_JS) { raw ->
                val json = YmWebViewFetcher.parseJsResult(raw) ?: return@evaluateJavascript
                val price = json.optDouble("price", 0.0)
                val src = json.optString("src", "")
                when {
                    saved -> Unit
                    json.optBoolean("blocked", false) ->
                        status = "Маркет просит проверку — пройдите её в окне ниже."
                    price > 0 && src == "price+old+pct" -> {
                        saved = true
                        status = "Цена с витрины считана: ${price.toInt()} ₽. Можно вернуться назад."
                        scope.launch {
                            repository.saveYmStorefrontPrice(vendorCode, price)
                            Toast.makeText(context, "Витрина Маркета: ${price.toInt()} ₽ сохранена", Toast.LENGTH_LONG).show()
                        }
                    }
                    else -> status = "Жду цену на странице… (откройте карточку товара полностью)"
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
            Text(
                text = status,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.fillMaxWidth().padding(12.dp)
            )
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webViewClient = WebViewClient()
                        holder[0] = this
                        loadUrl(startUrl)
                    }
                },
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
        }
    }
}
