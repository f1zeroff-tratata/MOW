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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

class PriceRepository(private val context: Context) {
    private val prefs = PrefsManager(context)
    private val dao = AppDatabase.getDatabase(context).productDao()

    val productsFlow = dao.getAllProductsFlow()

    suspend fun syncAllMarketplaces(): List<UnifiedProduct> = coroutineScope {
        val existingMap = dao.getAllProductsList().associateBy { it.vendorCode }
        val mergedMap = mutableMapOf<String, UnifiedProduct>()

        existingMap.forEach { (k, v) -> mergedMap[k] = v }

        val ymDeferred = async {
            if (prefs.ymApiKey.isNotEmpty() && prefs.ymBusinessId.isNotEmpty()) {
                runCatching {
                    val api = ApiFactory.createYmApi(prefs.ymApiKey)
                    val offers = api.getOffers(prefs.ymBusinessId, YmOfferRequest()).result?.offerMappings ?: emptyList()
                    val ids = offers.mapNotNull { it.offer?.offerId }
                    val recs = if (ids.isNotEmpty()) {
                        api.getRecommendations(prefs.ymBusinessId, YmRecRequest(ids)).result?.offers?.associateBy { it.offerId } ?: emptyMap()
                    } else emptyMap()
                    Pair(offers, recs)
                }.getOrNull()
            } else null
        }

        val ozonDeferred = async {
            if (prefs.ozonClientId.isNotEmpty() && prefs.ozonApiKey.isNotEmpty()) {
                runCatching {
                    ApiFactory.createOzonApi(prefs.ozonClientId, prefs.ozonApiKey).getPrices(OzonPriceRequest()).items ?: emptyList()
                }.getOrNull()
            } else null
        }

        val wbDeferred = async {
            if (prefs.wbToken.isNotEmpty()) {
                runCatching {
                    ApiFactory.createWbApi(prefs.wbToken).getGoods().data?.listGoods ?: emptyList()
                }.getOrNull()
            } else null
        }

        ymDeferred.await()?.let { (offers, recs) ->
            offers.mapNotNull { it.offer }.forEach { offer ->
                val code = offer.offerId
                val current = mergedMap[code] ?: UnifiedProduct(vendorCode = code, name = offer.name ?: code)
                val basePrice = offer.basicPrice?.value
                val buyerPrice = recs[code]?.cofinancePrice?.value ?: basePrice
                mergedMap[code] = current.copy(
                    name = offer.name ?: current.name,
                    ymPrice = basePrice,
                    ymBuyerPrice = buyerPrice
                )
            }
        }

        ozonDeferred.await()?.forEach { item ->
            val code = item.offer_id
            val current = mergedMap[code] ?: UnifiedProduct(vendorCode = code, name = code)
            val basePrice = item.price?.price?.toDoubleOrNull()
            val buyerPrice = item.price?.retail_price?.toDoubleOrNull()
                ?: item.price?.marketing_seller_price?.toDoubleOrNull()
                ?: basePrice
            mergedMap[code] = current.copy(
                ozonProductId = item.product_id,
                ozonPrice = basePrice,
                ozonBuyerPrice = buyerPrice
            )
        }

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
            dao.updateProduct(it.copy(ymPrice = newPrice))
        }
    }

    suspend fun updateOzonPrice(vendorCode: String, productId: Long, newPrice: Double) {
        val api = ApiFactory.createOzonApi(prefs.ozonClientId, prefs.ozonApiKey)
        api.updatePrices(OzonPriceUpdateRequest(listOf(OzonPriceUpdateItem(vendorCode, productId, newPrice.toInt().toString()))))
        dao.getProductByCode(vendorCode)?.let {
            dao.updateProduct(it.copy(ozonPrice = newPrice))
        }
    }

    suspend fun updateWbPrice(vendorCode: String, nmId: Long, newPrice: Double) {
        val api = ApiFactory.createWbApi(prefs.wbToken)
        api.uploadPrices(WbPriceUploadRequest(listOf(WbPriceUploadItem(nmId, newPrice.toInt(), 0))))
        dao.getProductByCode(vendorCode)?.let {
            dao.updateProduct(it.copy(wbPrice = newPrice))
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
