package com.example.pricemonitor

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.navigation.NavController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.work.*
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

val BrandBlue = Color(0xFF005BFF)
val BrandLightBg = Color(0xFFF3F6FB)
val CardSurface = Color(0xFFFFFFFF)

val AppColorScheme = lightColorScheme(
    primary = BrandBlue,
    onPrimary = Color.White,
    background = BrandLightBg,
    surface = CardSurface,
    surfaceVariant = Color(0xFFE7EDF6),
    onSurface = Color(0xFF14181F)
)

val AppTypography = Typography(
    titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 20.sp),
    titleMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 21.sp),
    bodyLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Normal, fontSize = 15.sp),
    bodyMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Normal, fontSize = 14.sp),
    labelMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, fontSize = 12.sp)
)

fun playSyncSuccessSound() {
    runCatching {
        val toneGen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
        toneGen.startTone(ToneGenerator.TONE_PROP_ACK, 200)
    }
}

class MainActivity : ComponentActivity() {
    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val prefs = PrefsManager(this)
        updateBackgroundWorker(this, prefs.isBackgroundMonitoringEnabled)

        setContent {
            MaterialTheme(
                colorScheme = AppColorScheme,
                typography = AppTypography
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    AppNavigation()
                }
            }
        }
    }

    companion object {
        private const val WORK_NAME = "PriceMonitorPeriodicWork"

        fun updateBackgroundWorker(context: android.content.Context, enabled: Boolean) {
            val workManager = WorkManager.getInstance(context)
            if (enabled) {
                val workRequest = PeriodicWorkRequestBuilder<PriceCheckWorker>(30, TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build()
                workManager.enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    workRequest
                )
            } else {
                workManager.cancelUniqueWork(WORK_NAME)
            }
        }
    }
}

@Composable
fun AppNavigation() {
    val navController = rememberNavController()
    val context = LocalContext.current
    val repository = remember { PriceRepository(context) }

    NavHost(navController = navController, startDestination = "list") {
        composable("list") { ProductListScreen(navController, repository) }
        composable("settings") { SettingsScreen(navController) }
        composable("sitecheck") { SiteCheckScreen(navController) }
        composable("ymautolink") { YmAutoLinkScreen(navController, repository) }
        composable("ymcapture/{vendorCode}") { backStackEntry ->
            val code = backStackEntry.arguments?.getString("vendorCode") ?: ""
            YmCaptureScreen(navController, repository, code)
        }
        composable("detail/{vendorCode}") { backStackEntry ->
            val code = backStackEntry.arguments?.getString("vendorCode") ?: ""
            ProductDetailScreen(navController, repository, code)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProductListScreen(navController: NavController, repository: PriceRepository) {
    val products by repository.productsFlow.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var isLoading by remember { mutableStateOf(false) }
    var progressText by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }

    val filteredProducts = remember(products, searchQuery) {
        if (searchQuery.isBlank()) products
        else products.filter {
            it.name.contains(searchQuery, ignoreCase = true) || it.vendorCode.contains(searchQuery, ignoreCase = true)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("БАНЕР24 • Цены МП", fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BrandBlue,
                    titleContentColor = Color.White,
                    actionIconContentColor = Color.White
                ),
                actions = {
                    IconButton(onClick = {
                        scope.launch {
                            isLoading = true
                            progressText = "Подключение к маркетплейсам..."
                            try {
                                val syncResult = repository.syncAllMarketplaces(useWebView = true) { status ->
                                    progressText = status
                                }
                                if (syncResult.successfulSources > 0) playSyncSuccessSound()
                                if (syncResult.errors.isEmpty()) {
                                    val skippedInfo = if (syncResult.storefrontSkipped > 0)
                                        "\nВитрин пропущено (считаны недавно): ${syncResult.storefrontSkipped}" else ""
                                    Toast.makeText(context, "Цены обновлены$skippedInfo", Toast.LENGTH_SHORT).show()
                                } else {
                                    val prefix = if (syncResult.successfulSources > 0) "Обновлено частично:\n" else "Не удалось обновить:\n"
                                    Toast.makeText(context, prefix + syncResult.errors.joinToString("\n"), Toast.LENGTH_LONG).show()
                                }
                            } catch (e: Exception) {
                                Toast.makeText(context, "Ошибка: ${e.friendlyMessage()}", Toast.LENGTH_LONG).show()
                            } finally {
                                isLoading = false
                                progressText = ""
                            }
                        }
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Обновить")
                    }
                    IconButton(onClick = { navController.navigate("settings") }) {
                        Icon(Icons.Default.Settings, contentDescription = "Настройки")
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            if (isLoading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = BrandBlue)
                if (progressText.isNotEmpty()) {
                    Text(
                        text = progressText,
                        style = MaterialTheme.typography.labelMedium,
                        color = BrandBlue,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = { Text("Поиск по артикулу или названию") },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                singleLine = true
            )

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(filteredProducts, key = { it.vendorCode }) { item ->
                    ProductCard(item = item, onClick = { navController.navigate("detail/${item.vendorCode}") })
                }
            }
        }
    }
}

@Composable
fun ProductCard(item: UnifiedProduct, onClick: () -> Unit) {
    val threshold = item.minBuyerPriceThreshold ?: 0.0
    // если цена витрины неизвестна, сравниваем с ценой API (витринная она не выше)
    val isYmAlert = threshold > 0 && ((item.ymBuyerPrice ?: item.ymPrice) ?: Double.MAX_VALUE) < threshold
    val isOzonAlert = threshold > 0 && ((item.ozonBuyerPrice ?: item.ozonPrice) ?: Double.MAX_VALUE) < threshold
    val isWbAlert = threshold > 0 && ((item.wbBuyerPrice ?: item.wbPrice) ?: Double.MAX_VALUE) < threshold

    Card(
        modifier = Modifier.fillMaxWidth().clickable { onClick() },
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = item.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Арт: ${item.vendorCode}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (item.ozonSku != null) {
                    Text(
                        text = " • SKU: ${item.ozonSku}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))

            MarketplacePriceRow(
                logoResId = R.drawable.ic_logo_ym,
                contentDesc = "Яндекс Маркет",
                basePrice = item.ymPrice,
                buyerPrice = item.ymBuyerPrice,
                isAlert = isYmAlert,
                normalRowBg = Color(0xFFFFF8DC)
            )
            Spacer(modifier = Modifier.height(6.dp))
            MarketplacePriceRow(
                logoResId = R.drawable.ic_logo_ozon,
                contentDesc = "Ozon",
                basePrice = item.ozonPrice,
                buyerPrice = item.ozonBuyerPrice,
                isAlert = isOzonAlert,
                normalRowBg = Color(0xFFEAF2FF)
            )
            Spacer(modifier = Modifier.height(6.dp))
            MarketplacePriceRow(
                logoResId = R.drawable.ic_logo_wb,
                contentDesc = "Wildberries",
                basePrice = item.wbPrice,
                buyerPrice = item.wbBuyerPrice,
                isAlert = isWbAlert,
                normalRowBg = Color(0xFFF6EAFF)
            )
        }
    }
}

@Composable
fun MarketplacePriceRow(
    logoResId: Int,
    contentDesc: String,
    basePrice: Double?,
    buyerPrice: Double?,
    isAlert: Boolean,
    normalRowBg: Color
) {
    val rowBg = if (isAlert) Color(0xFFFFE5E5) else normalRowBg

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(rowBg)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = painterResource(id = logoResId),
            contentDescription = contentDesc,
            modifier = Modifier.height(22.dp).width(92.dp)
        )
        // Перед скобками — фактическая цена с картой маркетплейса, в скобках — цена продавца по API
        if (buyerPrice != null || basePrice != null) {
            val mainStr = buyerPrice?.let { "${it.toInt()} ₽" } ?: "—"
            val apiStr = basePrice?.let { "${it.toInt()} ₽" } ?: "—"
            Text(
                text = "$mainStr ($apiStr)",
                style = MaterialTheme.typography.bodyLarge,
                color = if (isAlert) Color(0xFFD32F2F) else MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold
            )
        } else {
            Text(text = "—", style = MaterialTheme.typography.bodyMedium, color = Color.Gray)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(navController: NavController) {
    val context = LocalContext.current
    val prefs = remember { PrefsManager(context) }
    val settingsScope = rememberCoroutineScope()
    val settingsRepo = remember { PriceRepository(context) }
    var ttlText by remember { mutableStateOf(prefs.storefrontTtlMinutes.toString()) }
    var importText by remember { mutableStateOf("") }

    var ymBiz by remember { mutableStateOf(prefs.ymBusinessId) }
    var ymKey by remember { mutableStateOf(prefs.ymApiKey) }
    var ymCampaign by remember { mutableStateOf(prefs.ymCampaignId) }
    var ozClient by remember { mutableStateOf(prefs.ozonClientId) }
    var ozKey by remember { mutableStateOf(prefs.ozonApiKey) }
    var wbTok by remember { mutableStateOf(prefs.wbToken) }
    var bgEnabled by remember { mutableStateOf(prefs.isBackgroundMonitoringEnabled) }
    var bgWebView by remember { mutableStateOf(prefs.bgOzonWebViewEnabled) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Настройки API и фона") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BrandBlue,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White
                ),
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) { Icon(Icons.Default.ArrowBack, "Назад") }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Фоновый мониторинг цен",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (bgEnabled) "Включён (проверка каждые 30 мин)" else "Выключен (только вручную)",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = bgEnabled,
                        onCheckedChange = { checked ->
                            bgEnabled = checked
                            prefs.isBackgroundMonitoringEnabled = checked
                            MainActivity.updateBackgroundWorker(context, checked)
                            val msg = if (checked) "Фоновый мониторинг включён" else "Фоновый мониторинг отключён"
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        },
                        colors = SwitchDefaults.colors(checkedTrackColor = BrandBlue)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Витрины Ozon и Маркета в фоне", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Проверять цены на сайтах Ozon и Яндекс Маркета (WebView) при фоновой проверке — только для товаров с заданным порогом. Экспериментально, расходует трафик и батарею.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = bgWebView,
                    onCheckedChange = { checked ->
                        bgWebView = checked
                        prefs.bgOzonWebViewEnabled = checked
                    },
                    colors = SwitchDefaults.colors(checkedTrackColor = BrandBlue)
                )
            }

            OutlinedButton(
                onClick = { navController.navigate("sitecheck") },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Пройти проверку на сайтах (Ozon / Маркет)") }
            Text(
                text = "Если Ozon или Яндекс Маркет блокируют загрузку цен с витрины (капча, «нет соединения»), откройте сайт здесь и пройдите проверку один раз.",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Divider()

            Text("Скорость обновления", style = MaterialTheme.typography.titleMedium, color = BrandBlue)
            OutlinedTextField(
                value = ttlText,
                onValueChange = { v ->
                    ttlText = v.filter { it.isDigit() }.take(4)
                    prefs.storefrontTtlMinutes = ttlText.toIntOrNull() ?: 0
                },
                label = { Text("Не перезагружать витрину чаще, чем раз в N минут") },
                supportingText = { Text("API обновляются всегда за секунды. Цены витрин (Ozon, Маркет) считываются медленно, поэтому недавно считанные пропускаются. 0 — всегда обновлять все.") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(
                onClick = {
                    settingsScope.launch {
                        settingsRepo.resetStorefrontCache()
                        Toast.makeText(context, "Кэш витрин сброшен: следующее обновление загрузит все цены заново", Toast.LENGTH_LONG).show()
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Сбросить кэш витрин") }

            Divider()

            Text("Привязка карточек Маркета", style = MaterialTheme.typography.titleMedium, color = BrandBlue)
            Button(
                onClick = { navController.navigate("ymautolink") },
                colors = ButtonDefaults.buttonColors(containerColor = BrandBlue),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Найти карточки Маркета автоматически") }
            Text(
                text = "Приложение само найдёт карточки ваших товаров на странице магазина по названиям. Вручную можно задать только то, что не нашлось.",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = importText,
                onValueChange = { importText = it },
                label = { Text("Артикул;Артикул Маркета (по строке на товар)") },
                supportingText = { Text("Например: 00762274;103529473523. Можно вместо артикула Маркета вставить ссылку на карточку.") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(
                onClick = {
                    settingsScope.launch {
                        val (ok, skipped) = settingsRepo.importYmLinks(importText)
                        Toast.makeText(context, "Привязано: $ok, пропущено: $skipped", Toast.LENGTH_LONG).show()
                        if (ok > 0) importText = ""
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Загрузить соответствия") }

            Divider()

            Text("Яндекс Маркет", style = MaterialTheme.typography.titleMedium, color = BrandBlue)
            OutlinedTextField(value = ymBiz, onValueChange = { ymBiz = it }, label = { Text("Business ID") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = ymKey, onValueChange = { ymKey = it }, label = { Text("Api-Key (OAuth / Токен)") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                value = ymCampaign,
                onValueChange = { ymCampaign = it },
                label = { Text("Campaign ID магазина (необязательно)") },
                supportingText = { Text("Для цены, которую видит покупатель. Пусто — определится автоматически; несколько магазинов — через запятую") },
                modifier = Modifier.fillMaxWidth()
            )

            Divider()
            Text("Ozon Seller", style = MaterialTheme.typography.titleMedium, color = BrandBlue)
            OutlinedTextField(value = ozClient, onValueChange = { ozClient = it }, label = { Text("Client-Id") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = ozKey, onValueChange = { ozKey = it }, label = { Text("Api-Key") }, modifier = Modifier.fillMaxWidth())

            Divider()
            Text("Wildberries", style = MaterialTheme.typography.titleMedium, color = BrandBlue)
            OutlinedTextField(value = wbTok, onValueChange = { wbTok = it }, label = { Text("Токен Стандарт (Цены и скидки)") }, modifier = Modifier.fillMaxWidth())

            Button(
                onClick = {
                    prefs.ymBusinessId = ymBiz
                    prefs.ymApiKey = ymKey
                    prefs.ymCampaignId = ymCampaign
                    prefs.ozonClientId = ozClient
                    prefs.ozonApiKey = ozKey
                    prefs.wbToken = wbTok
                    Toast.makeText(context, "Ключи сохранены", Toast.LENGTH_SHORT).show()
                    navController.popBackStack()
                },
                colors = ButtonDefaults.buttonColors(containerColor = BrandBlue),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().height(50.dp)
            ) {
                Text("Сохранить настройки", fontSize = 16.sp)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProductDetailScreen(navController: NavController, repository: PriceRepository, vendorCode: String) {
    val products by repository.productsFlow.collectAsState(initial = emptyList())
    val product = products.find { it.vendorCode == vendorCode } ?: return
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var ymInput by remember(product.ymPrice) { mutableStateOf(product.ymPrice?.toInt()?.toString() ?: "") }
    var ozonInput by remember(product.ozonSellerPrice, product.ozonPrice) {
        mutableStateOf((product.ozonSellerPrice ?: product.ozonPrice)?.toInt()?.toString() ?: "")
    }
    var wbInput by remember(product.wbPrice) { mutableStateOf(product.wbPrice?.toInt()?.toString() ?: "") }
    var ymUrlInput by remember(product.ymPageUrl) { mutableStateOf(product.ymPageUrl ?: "") }
    var thresholdInput by remember(product.minBuyerPriceThreshold) { mutableStateOf(product.minBuyerPriceThreshold?.toInt()?.toString() ?: "") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Редактирование: ${product.vendorCode}") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BrandBlue,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White
                ),
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) { Icon(Icons.Default.ArrowBack, "Назад") }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(product.name, style = MaterialTheme.typography.titleMedium)

            OutlinedTextField(
                value = thresholdInput,
                onValueChange = { thresholdInput = it },
                label = { Text("Порог уведомления (мин. цена покупателя, ₽)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = {
                    scope.launch {
                        repository.saveThreshold(vendorCode, thresholdInput.toDoubleOrNull())
                        Toast.makeText(context, "Порог сохранен", Toast.LENGTH_SHORT).show()
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = BrandBlue),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Сохранить порог уведомления") }

            Divider()

            PriceEditRow("Яндекс Маркет (₽)", ymInput, { ymInput = it }) {
                val p = ymInput.toDoubleOrNull() ?: return@PriceEditRow
                scope.launch {
                    runCatching { repository.updateYmPrice(vendorCode, p) }
                        .onSuccess { Toast.makeText(context, "Цена ЯМ обновлена", Toast.LENGTH_SHORT).show() }
                        .onFailure { Toast.makeText(context, "Ошибка ЯМ: ${it.friendlyMessage()}", Toast.LENGTH_LONG).show() }
                }
            }
            OutlinedTextField(
                value = ymUrlInput,
                onValueChange = { ymUrlInput = it },
                label = { Text("Ссылка на карточку или Артикул Маркета") },
                supportingText = { Text("У каждого размера свой Артикул Маркета (строка «Артикул Маркета» на странице товара), например 103573936316. Цена витрины считывается именно с этой карточки") },
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            repository.saveYmPageUrl(product.vendorCode, ymUrlInput)
                            Toast.makeText(context, "Ссылка сохранена", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Сохранить ссылку") }
                Button(
                    onClick = {
                        if (ymUrlInput.isBlank()) {
                            Toast.makeText(context, "Сначала вставьте ссылку на карточку или её Артикул Маркета", Toast.LENGTH_LONG).show()
                        } else {
                            scope.launch {
                                repository.saveYmPageUrl(product.vendorCode, ymUrlInput)
                                navController.navigate("ymcapture/${product.vendorCode}")
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = BrandBlue),
                    modifier = Modifier.weight(1f)
                ) { Text("Считать цену с Маркета") }
            }
            if (product.ymRawDebug?.contains("(цена магазина)") == true) {
                Text(
                    "Покупатель видит цену магазина. Кнопка меняет базовую цену кабинета — на витрине цена магазина может остаться прежней (подробности в диагностике ниже).",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (product.ozonProductId != null) {
                PriceEditRow("Ozon: цена продавца (₽)", ozonInput, { ozonInput = it }) {
                    val p = ozonInput.toDoubleOrNull() ?: return@PriceEditRow
                    scope.launch {
                        runCatching { repository.updateOzonPrice(vendorCode, product.ozonProductId, p) }
                            .onSuccess { Toast.makeText(context, "Цена Ozon обновлена", Toast.LENGTH_SHORT).show() }
                            .onFailure { Toast.makeText(context, "Ошибка Ozon: ${it.friendlyMessage()}", Toast.LENGTH_LONG).show() }
                    }
                }
                if (product.ozonBuyerPrice != null && product.ozonBuyerPrice != product.ozonPrice) {
                    Text(
                        "На витрине Ozon (с картой): ${product.ozonBuyerPrice.toInt()} ₽. Цена API: ${product.ozonPrice?.toInt() ?: "—"} ₽",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (product.wbNmId != null) {
                PriceEditRow("Wildberries: цена со скидкой (₽)", wbInput, { wbInput = it }) {
                    val p = wbInput.toDoubleOrNull() ?: return@PriceEditRow
                    scope.launch {
                        runCatching { repository.updateWbPrice(vendorCode, product.wbNmId, p) }
                            .onSuccess { Toast.makeText(context, "Цена WB обновлена", Toast.LENGTH_SHORT).show() }
                            .onFailure { Toast.makeText(context, "Ошибка WB: ${it.friendlyMessage()}", Toast.LENGTH_LONG).show() }
                    }
                }
                val wbDiscountInfo = product.wbDiscount?.takeIf { it > 0 }
                if (wbDiscountInfo != null) {
                    Text(
                        "Скидка продавца $wbDiscountInfo% сохранится, базовая цена" +
                            (product.wbBasePrice?.let { " (сейчас ${it.toInt()} ₽)" } ?: "") + " пересчитается",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            val ymDebugData = (product.ymRawDebug ?: "") +
                (product.ymStoreNote?.let { "\nВитрина (перед скобками): $it" } ?: "")
            if (!ymDebugData.isNullOrEmpty()) {
                Divider()
                Text(
                    "Диагностика Яндекс Маркета:",
                    style = MaterialTheme.typography.titleMedium,
                    color = BrandBlue
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF1E222A))
                        .padding(10.dp)
                ) {
                    Text(
                        text = ymDebugData,
                        color = Color(0xFF8CE99A),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            val debugData = (product.ozonStoreNote?.let { "Витрина: $it\n" } ?: "") + (product.ozonRawDebug ?: "")
            if (!debugData.isNullOrEmpty()) {
                Divider()
                Text(
                    "Диагностика (WebView и API):",
                    style = MaterialTheme.typography.titleMedium,
                    color = BrandBlue
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF1E222A))
                        .padding(10.dp)
                ) {
                    Text(
                        text = debugData,
                        color = Color(0xFF8CE99A),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}

@Composable
fun PriceEditRow(label: String, value: String, onValueChange: (String) -> Unit, onSave: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f)
        )
        Button(
            onClick = onSave,
            colors = ButtonDefaults.buttonColors(containerColor = BrandBlue)
        ) { Text("Применить") }
    }
}
