package com.example.pricemonitor

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

val BrandBlue = Color(0xFF0066CC)
val LightBg = Color(0xFFF3F6FA)

val BrandColorScheme = lightColorScheme(
    primary = BrandBlue,
    onPrimary = Color.White,
    background = LightBg,
    surface = Color.White,
    surfaceVariant = Color(0xFFE9EFF6),
    onSurface = Color(0xFF1A1C1E)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {}.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val workRequest = PeriodicWorkRequestBuilder<PriceCheckWorker>(30, TimeUnit.MINUTES).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "mp_price_monitor",
            ExistingPeriodicWorkPolicy.KEEP,
            workRequest
        )

        setContent {
            MaterialTheme(colorScheme = BrandColorScheme) {
                AppNavigation()
            }
        }
    }
}

@Composable
fun AppNavigation() {
    val navController = rememberNavController()
    val context = LocalContext.current
    val repo = remember { PriceRepository(context) }
    val products by repo.productsFlow.collectAsState(initial = emptyList())

    NavHost(navController = navController, startDestination = "list") {
        composable("list") {
            ProductListScreen(
                products = products,
                repo = repo,
                onOpenSettings = { navController.navigate("settings") },
                onSelectProduct = { vendorCode -> navController.navigate("detail/$vendorCode") }
            )
        }
        composable("settings") {
            SettingsScreen(onBack = { navController.popBackStack() })
        }
        composable("detail/{vendorCode}") { backStackEntry ->
            val code = backStackEntry.arguments?.getString("vendorCode") ?: ""
            val product = products.find { it.vendorCode == code }
            if (product != null) {
                ProductDetailScreen(
                    product = product,
                    repo = repo,
                    onBack = { navController.popBackStack() }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProductListScreen(
    products: List<UnifiedProduct>,
    repo: PriceRepository,
    onOpenSettings: () -> Unit,
    onSelectProduct: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isLoading by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    val filteredProducts = products.filter {
        it.name.contains(searchQuery, ignoreCase = true) || it.vendorCode.contains(searchQuery, ignoreCase = true)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("БАНЕР24 — Цены МП", fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BrandBlue,
                    titleContentColor = Color.White,
                    actionIconContentColor = Color.White
                ),
                actions = {
                    IconButton(onClick = {
                        scope.launch {
                            isLoading = true
                            try {
                                repo.syncAllMarketplaces()
                                Toast.makeText(context, "Цены обновлены", Toast.LENGTH_SHORT).show()
                            } catch (e: Exception) {
                                Toast.makeText(context, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show()
                            } finally {
                                isLoading = false
                            }
                        }
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Обновить")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Настройки API")
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize().background(LightBg)) {
            if (isLoading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = { Text("Поиск по артикулу или названию") },
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                singleLine = true
            )

            if (filteredProducts.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Нет товаров. Настройте ключи API и нажмите обновить.")
                }
            } else {
                LazyColumn(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                    items(filteredProducts) { item ->
                        ProductCard(item = item, onClick = { onSelectProduct(item.vendorCode) })
                    }
                }
            }
        }
    }
}

@Composable
fun ProductCard(item: UnifiedProduct, onClick: () -> Unit) {
    val threshold = item.minBuyerPriceThreshold
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).clickable { onClick() },
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = item.name,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(text = "Арт: ${item.vendorCode}", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
            Spacer(modifier = Modifier.height(8.dp))

            PriceRow("Я.Маркет", item.ymPrice, item.ymBuyerPrice, threshold)
            PriceRow("Ozon", item.ozonPrice, item.ozonBuyerPrice, threshold)
            PriceRow("Wildberries", item.wbPrice, item.wbBuyerPrice, threshold)

            if (threshold != null) {
                Text(
                    text = "Порог уведомления: ${threshold.toInt()} ₽",
                    style = MaterialTheme.typography.labelSmall,
                    color = BrandBlue,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

@Composable
fun PriceRow(mpName: String, basePrice: Double?, buyerPrice: Double?, threshold: Double?) {
    val isAlert = threshold != null && buyerPrice != null && buyerPrice < threshold
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = mpName, style = MaterialTheme.typography.bodyMedium)
        val baseStr = basePrice?.toInt()?.let { "$it ₽" } ?: "—"
        val buyerStr = buyerPrice?.toInt()?.let { "(пок: $it ₽)" } ?: ""
        Text(
            text = "$baseStr $buyerStr",
            fontWeight = if (isAlert) FontWeight.Bold else FontWeight.Normal,
            color = if (isAlert) Color.Red else Color.Unspecified
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProductDetailScreen(product: UnifiedProduct, repo: PriceRepository, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var ymInput by remember { mutableStateOf(product.ymPrice?.toInt()?.toString() ?: "") }
    var ozonInput by remember { mutableStateOf(product.ozonPrice?.toInt()?.toString() ?: "") }
    var wbInput by remember { mutableStateOf(product.wbPrice?.toInt()?.toString() ?: "") }
    var thresholdInput by remember { mutableStateOf(product.minBuyerPriceThreshold?.toInt()?.toString() ?: "") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Редактирование цен") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BrandBlue,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = "Назад") }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(product.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("Артикул: ${product.vendorCode}", color = Color.Gray)

            MarketplaceEditBlock(
                title = "Яндекс Маркет (для пок: ${product.ymBuyerPrice?.toInt() ?: "—"} ₽)",
                value = ymInput,
                onValueChange = { ymInput = it },
                enabled = product.ymPrice != null,
                onSave = {
                    val price = ymInput.toDoubleOrNull() ?: return@MarketplaceEditBlock
                    scope.launch {
                        runCatching { repo.updateYmPrice(product.vendorCode, price) }
                            .onSuccess { Toast.makeText(context, "Цена ЯМ отправлена", Toast.LENGTH_SHORT).show() }
                            .onFailure { Toast.makeText(context, "Ошибка ЯМ: ${it.message}", Toast.LENGTH_LONG).show() }
                    }
                }
            )

            MarketplaceEditBlock(
                title = "Ozon (для пок: ${product.ozonBuyerPrice?.toInt() ?: "—"} ₽)",
                value = ozonInput,
                onValueChange = { ozonInput = it },
                enabled = product.ozonProductId != null,
                onSave = {
                    val price = ozonInput.toDoubleOrNull() ?: return@MarketplaceEditBlock
                    val pid = product.ozonProductId ?: return@MarketplaceEditBlock
                    scope.launch {
                        runCatching { repo.updateOzonPrice(product.vendorCode, pid, price) }
                            .onSuccess { Toast.makeText(context, "Цена Ozon отправлена", Toast.LENGTH_SHORT).show() }
                            .onFailure { Toast.makeText(context, "Ошибка Ozon: ${it.message}", Toast.LENGTH_LONG).show() }
                    }
                }
            )

            MarketplaceEditBlock(
                title = "Wildberries (для пок: ${product.wbBuyerPrice?.toInt() ?: "—"} ₽)",
                value = wbInput,
                onValueChange = { wbInput = it },
                enabled = product.wbNmId != null,
                onSave = {
                    val price = wbInput.toDoubleOrNull() ?: return@MarketplaceEditBlock
                    val nmId = product.wbNmId ?: return@MarketplaceEditBlock
                    scope.launch {
                        runCatching { repo.updateWbPrice(product.vendorCode, nmId, price) }
                            .onSuccess { Toast.makeText(context, "Цена WB отправлена", Toast.LENGTH_SHORT).show() }
                            .onFailure { Toast.makeText(context, "Ошибка WB: ${it.message}", Toast.LENGTH_LONG).show() }
                    }
                }
            )

            Divider()

            Text("Контроль снижения цены площадкой", fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = thresholdInput,
                onValueChange = { thresholdInput = it },
                label = { Text("Минимальный порог цены покупателя (₽)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = {
                    scope.launch {
                        repo.saveThreshold(product.vendorCode, thresholdInput.toDoubleOrNull())
                        Toast.makeText(context, "Порог сохранен", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Сохранить порог уведомления")
            }

            if (!product.ozonRawJson.isNullOrEmpty()) {
                Divider()
                Text("Диагностика: сырой ответ Ozon API", fontWeight = FontWeight.Bold, color = Color.Gray)
                Surface(
                    color = Color(0xFF1E1E1E),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = product.ozonRawJson,
                        color = Color(0xFF9CDCFE),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun MarketplaceEditBlock(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    onSave: () -> Unit
) {
    Column {
        Text(title, fontWeight = FontWeight.SemiBold)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            Button(onClick = onSave, enabled = enabled) {
                Text("Применить")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { PrefsManager(context) }

    var ymBiz by remember { mutableStateOf(prefs.ymBusinessId) }
    var ymKey by remember { mutableStateOf(prefs.ymApiKey) }
    var ozonId by remember { mutableStateOf(prefs.ozonClientId) }
    var ozonKey by remember { mutableStateOf(prefs.ozonApiKey) }
    var wbToken by remember { mutableStateOf(prefs.wbToken) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Настройки API ключей") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BrandBlue,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = "Назад") }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Яндекс Маркет", fontWeight = FontWeight.Bold)
            OutlinedTextField(value = ymBiz, onValueChange = { ymBiz = it }, label = { Text("Business ID") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = ymKey, onValueChange = { ymKey = it }, label = { Text("Api-Key") }, modifier = Modifier.fillMaxWidth())

            Divider()
            Text("Ozon Seller", fontWeight = FontWeight.Bold)
            OutlinedTextField(value = ozonId, onValueChange = { ozonId = it }, label = { Text("Client-Id") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = ozonKey, onValueChange = { ozonKey = it }, label = { Text("Api-Key") }, modifier = Modifier.fillMaxWidth())

            Divider()
            Text("Wildberries", fontWeight = FontWeight.Bold)
            OutlinedTextField(value = wbToken, onValueChange = { wbToken = it }, label = { Text("Токен (категория Цены и скидки)") }, modifier = Modifier.fillMaxWidth())

            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = {
                    prefs.ymBusinessId = ymBiz
                    prefs.ymApiKey = ymKey
                    prefs.ozonClientId = ozonId
                    prefs.ozonApiKey = ozonKey
                    prefs.wbToken = wbToken
                    Toast.makeText(context, "Ключи сохранены", Toast.LENGTH_SHORT).show()
                    onBack()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Сохранить настройки")
            }
        }
    }
}
