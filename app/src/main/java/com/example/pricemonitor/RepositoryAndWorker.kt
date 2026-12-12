package com.example.pricemonitor

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.gson.GsonBuilder
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

class PriceRepository(private val context: Context) {
    private val prefs = PrefsManager(context)
    private val dao = AppDatabase.getDatabase(context).productDao()
    private val prettyGson = GsonBuilder().setPrettyPrinting().create()

    val productsFlow = dao.getAllProductsFlow()

    suspend fun syncAllMarketplaces(): List<UnifiedProduct> = coroutineScope {
        val existingMap = dao.getAllProductsList().associateBy { it.vendorCode }
        val mergedMap = mutableMapOf<String, UnifiedProduct>()

        existingMap.forEach { (k, v) -> mergedMap[k] = v }

        // 1. Запрос Яндекс Маркета
        val ymDeferred = async {
            if (prefs.ymApiKey.isNotEmpty() && prefs.ymBusinessId.isNotEmpty()) {
                val api = ApiFactory.createYmApi(prefs.ymApiKey)
                api.getOffers(prefs.ymBusinessId, YmOfferRequest()).result?.offerMappings ?: emptyList()
            } else null
        }

        // 2. Запрос Ozon (Цены + SKU)
        val ozonDeferred = async {
            if (prefs.ozonClientId.isNotEmpty() && prefs.ozonApiKey.isNotEmpty()) {
                val api = ApiFactory.createOzonApi(prefs.ozonClientId, prefs.ozonApiKey)
                val resp = api.getPrices(OzonPriceRequest())
                val rawItems = resp.items ?: resp.result?.items ?: emptyList()

                val offerIds = rawItems.mapNotNull { it.get("offer_id")?.asString }
                val skuMap = mutableMapOf<String, Long>()
                if (offerIds.isNotEmpty()) {
                    runCatching {
                        val infoResp = api.getProductInfoList(OzonInfoListRequest(offerIds))
                        val infoItems = infoResp.items ?: infoResp.result?.items ?: emptyList()
                        infoItems.forEach { info ->
                            val code = info.offer_id ?: return@forEach
                            val sku = info.sku?.takeIf { it > 0 }
                                ?: info.sources?.firstOrNull()?.sku?.takeIf { it > 0 }
                            if (sku != null) skuMap[code] = sku
                        }
                    }
                }
                Pair(rawItems, skuMap)
            } else null
        }

        // 3. Запрос Wildberries
        val wbDeferred = async {
            if (prefs.wbToken.isNotEmpty()) {
                ApiFactory.createWbApi(prefs.wbToken).getGoods().data?.listGoods ?: emptyList()
            } else null
        }

        // Склейка данных ЯМ
        ymDeferred.await()?.mapNotNull { it.offer }?.forEach { offer ->
            val code = offer.offerId
            val current = mergedMap[code] ?: UnifiedProduct(vendorCode = code, name = offer.name ?: code)
            val basePrice = offer.basicPrice?.value
            mergedMap[code] = current.copy(
                name = offer.name ?: current.name,
                ymPrice = basePrice,
                ymBuyerPrice = basePrice
            )
        }

        // Склейка данных Ozon + Попытка получения витринной цены по SKU
        ozonDeferred.await()?.let { (rawItems, skuMap) ->
            val publicApi = ApiFactory.createOzonPublicApi()
            rawItems.forEach { rawObj ->
                val code = rawObj.get("offer_id")?.asString ?: return@forEach
                val productId = rawObj.get("product_id")?.asLong
                val priceObj = rawObj.getAsJsonObject("price")

                val sellerBase = priceObj?.get("marketing_seller_price")?.asDouble?.takeIf { it > 0 }
                    ?: priceObj?.get("price")?.asDouble?.takeIf { it > 0 }

                val sku = skuMap[code]
                var storefrontSitePrice: Double? = null
                var storefrontCardPrice: Double? = null
                var publicDebugStatus = "SKU: ${sku ?: "не найден"}"

                if (sku != null) {
                    runCatching {
                        delay(150) // Небольшая пауза между запросами к витрине
                        val pageJson = publicApi.getProductPage("/product/$sku/")
                        val rawStr = pageJson.toString()
                        val cardMatch = Regex(""cardPrice":"([0-9\s\u00A0]+)").find(rawStr)
                        val regularMatch = Regex(""price":"([0-9\s\u00A0]+)").find(rawStr)

                        storefrontCardPrice = cardMatch?.groupValues?.get(1)?.replace(Regex("[^0-9]"), "")?.toDoubleOrNull()
                        storefrontSitePrice = regularMatch?.groupValues?.get(1)?.replace(Regex("[^0-9]"), "")?.toDoubleOrNull()
                        publicDebugStatus = "SKU: $sku | Сайт: ${storefrontSitePrice ?: "—"} | OzonКарта: ${storefrontCardPrice ?: "—"}"
                    }.onFailure {
                        publicDebugStatus = "SKU: $sku | Витрина недоступна (${it.message})"
                    }
                }

                val current = mergedMap[code] ?: UnifiedProduct(vendorCode = code, name = code)
                mergedMap[code] = current.copy(
                    ozonProductId = productId,
                    ozonSku = sku,
                    ozonPrice = storefrontSitePrice ?: sellerBase,
                    ozonBuyerPrice = storefrontCardPrice ?: storefrontSitePrice ?: sellerBase,
                    ozonRawDebug = "$publicDebugStatus

${prettyGson.toJson(rawObj)}"
                )
            }
        }

        // Склейка данных WB
        wbDeferred.await()?.forEach { good ->
            val code = good.vendorCode
            val current = mergedMap[code] ?: UnifiedProduct(vendorCode = code, name = code)
            val size = good.sizes?.firstOrNull()
            val basePrice = size?.discountedPrice ?: size?.price
            val buyerPrice = size?.clubDiscountedPrice ?: basePrice
            mergedMap[code] = current.copy(
                wbNmId = good.nmID,
                wbPrice = basePrice,
                wbBuyerPrice = buyerPrice
            )
        }

        val finalList = mergedMap.values.toList()
        dao.insertAll(finalList)
        return@coroutineScope finalList
    }

    suspend fun updateYmPrice(vendorCode: String, newPrice: Double) {
        val api = ApiFactory.createYmApi(prefs.ymApiKey)
        api.updatePrices(prefs.ymBusinessId, YmPriceUpdateRequest(listOf(YmOfferPriceUpdate(vendorCode, YmPriceInput(newPrice)))))
        dao.getProductByCode(vendorCode)?.let {
            dao.updateProduct(it.copy(ymPrice = newPrice, ymBuyerPrice = newPrice))
        }
    }

    suspend fun updateOzonPrice(vendorCode: String, productId: Long, newPrice: Double) {
        val api = ApiFactory.createOzonApi(prefs.ozonClientId, prefs.ozonApiKey)
        api.updatePrices(OzonPriceUpdateRequest(listOf(OzonPriceUpdateItem(vendorCode, productId, newPrice.toInt().toString()))))
        dao.getProductByCode(vendorCode)?.let {
            dao.updateProduct(it.copy(ozonPrice = newPrice, ozonBuyerPrice = newPrice))
        }
    }

    suspend fun updateWbPrice(vendorCode: String, nmId: Long, newPrice: Double) {
        val api = ApiFactory.createWbApi(prefs.wbToken)
        api.uploadPrices(WbPriceUploadRequest(listOf(WbPriceUploadItem(nmId, newPrice.toInt(), 0))))
        dao.getProductByCode(vendorCode)?.let {
            dao.updateProduct(it.copy(wbPrice = newPrice, wbBuyerPrice = newPrice))
        }
    }

    suspend fun saveThreshold(vendorCode: String, threshold: Double?) {
        dao.getProductByCode(vendorCode)?.let {
            dao.updateProduct(it.copy(minBuyerPriceThreshold = threshold))
        }
    }
}

object NotificationHelper {
    private const val CHANNEL_ID = "price_alerts_channel"

    fun showPriceAlert(context: Context, id: Int, title: String, text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Контроль цен МП", NotificationManager.IMPORTANCE_HIGH)
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)

        NotificationManagerCompat.from(context).notify(id, builder.build())
    }
}

class PriceCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        return try {
            val repo = PriceRepository(applicationContext)
            val products = repo.syncAllMarketplaces()

            products.forEachIndexed { index, product ->
                val threshold = product.minBuyerPriceThreshold ?: return@forEachIndexed
                val drops = mutableListOf<String>()

                if ((product.ymBuyerPrice ?: Double.MAX_VALUE) < threshold) drops.add("ЯМ: ${product.ymBuyerPrice?.toInt()}₽")
                if ((product.ozonBuyerPrice ?: Double.MAX_VALUE) < threshold) drops.add("Ozon: ${product.ozonBuyerPrice?.toInt()}₽")
                if ((product.wbBuyerPrice ?: Double.MAX_VALUE) < threshold) drops.add("WB: ${product.wbBuyerPrice?.toInt()}₽")

                if (drops.isNotEmpty()) {
                    NotificationHelper.showPriceAlert(
                        applicationContext,
                        index + 100,
                        "Цена ниже порога (${threshold.toInt()}₽): ${product.name}",
                        drops.joinToString(" | ")
                    )
                }
            }
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }
}
