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
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.navigation.NavController

private const val OZON_URL = "https://www.ozon.ru/"
private const val MARKET_URL = "https://market.yandex.ru/"

/**
 * Видимый браузер внутри приложения. Если Ozon или Яндекс Маркет блокируют скрытую загрузку
 * (антибот / «Вы не робот?»), здесь можно один раз пройти проверку вручную: cookie общие для
 * всех WebView приложения, поэтому дальше скрытые загрузки цен используют уже пройденную проверку.
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SiteCheckScreen(navController: NavController) {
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

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Проверка на сайтах") },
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
                text = "Откройте сайт, при необходимости пройдите проверку («Я не робот»), дождитесь загрузки страницы и нажмите «Готово». Затем обновите цены.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(12.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { holder[0]?.loadUrl(OZON_URL) },
                    colors = ButtonDefaults.buttonColors(containerColor = BrandBlue)
                ) { Text("Ozon") }
                Button(
                    onClick = { holder[0]?.loadUrl(MARKET_URL) },
                    colors = ButtonDefaults.buttonColors(containerColor = BrandBlue)
                ) { Text("Маркет") }
                OutlinedButton(
                    onClick = {
                        CookieManager.getInstance().flush()
                        navController.popBackStack()
                    }
                ) { Text("Готово") }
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
                        loadUrl(OZON_URL)
                    }
                },
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
        }
    }
}
