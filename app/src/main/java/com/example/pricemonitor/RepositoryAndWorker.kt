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
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Результат синхронизации: список товаров + ошибки по каждому маркетплейсу отдельно. */
data class SyncResult(
    val products: List<UnifiedProduct>,
    val errors: List<String>,
    /** Сколько маркетплейсов реально вернули данные в этом запуске. */
    val successfulSources: Int
)

private data class OzonFetched(val items: List<JsonObject>, val skuMap: Map<String, Long>)

/** Цена товара в конкретном магазине Яндекс Маркета (campaignPrice переопределяет basicPrice). */
private data class YmStorePrice(
    val price: Double,
    val basePrice: Double?,
    val campaignPrice: Double?,
    val discountBase: Double?,
    val campaignId: Long,
    val status: String?
)

private data class YmListed(val offer: YmOffer, val marketSku: Long?, val modelId: Long?)

private data class YmFetched(val offers: List<YmListed>, val storePrices: Map<String, YmStorePrice>)

private fun fmtPrice(v: Double?): String = v?.let { "${it.toInt()} ₽" } ?: "—"

// --- безопасное чтение полей JSON (JsonNull / строки / отсутствие поля) ---
private fun JsonObject.dbl(name: String): Double? {
    val e = get(name) ?: return null
    if (e.isJsonNull) return null
    return runCatching { e.asDouble }.getOrNull()?.takeIf { it > 0 }
}

private fun JsonObject.lng(name: String): Long? {
    val e = get(name) ?: return null
    if (e.isJsonNull) return null
    return runCatching { e.asLong }.getOrNull()
}

private fun JsonObject.str(name: String): String? {
    val e = get(name) ?: return null
    if (e.isJsonNull) return null
    return runCatching { e.asString }.getOrNull()
}

class PriceRepository(private val context: Context) {
    private val prefs = PrefsManager(context)
    private val dao = AppDatabase.getDatabase(context).productDao()
    private val prettyGson = GsonBuilder().setPrettyPrinting().create()

    val productsFlow = dao.getAllProductsFlow()

    /** Выполняет блок; при ошибке записывает её (с названием маркетплейса) и возвращает null. */
    private suspend fun <T> attempt(
        label: String,
        errors: MutableList<String>,
        block: suspend () -> T?
    ): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        errors.add("$label: ${e.friendlyMessage()}")
        null
    }

    // ---------------- ЗАГРУЗКА С ПАГИНАЦИЕЙ ----------------

    private suspend fun fetchYmOffers(): List<YmListed> {
        val api = ApiFactory.createYmApi(prefs.ymApiKey)
        val all = mutableListOf<YmListed>()
        var token: String? = null
        var guard = 0
        do {
            val resp = withRateLimitRetry {
                api.getOffers(prefs.ymBusinessId, YmOfferRequest(), token, 200)
            }
            resp.result?.offerMappings?.forEach { om ->
                val offer = om.offer ?: return@forEach
                all.add(YmListed(offer, om.mapping?.marketSku, om.mapping?.marketModelId))
            }
            token = resp.result?.paging?.nextPageToken?.takeIf { it.isNotBlank() }
            guard++
        } while (token != null && guard < 200)
        return all
    }

    private fun isBetterYm(a: YmStorePrice, b: YmStorePrice): Boolean {
        val aPub = a.status == "PUBLISHED"
        val bPub = b.status == "PUBLISHED"
        if (aPub != bPub) return aPub
        return a.price < b.price
    }

    /** ID магазинов: из настроек (через запятую) или автоматически из GET v2/campaigns. */
    private suspend fun resolveYmCampaignIds(api: YandexMarketApi): List<Long> {
        val manual = prefs.ymCampaignId.split(",", ";", " ").mapNotNull { it.trim().toLongOrNull() }
        if (manual.isNotEmpty()) return manual

        val ids = mutableListOf<Long>()
        var page = 1
        var guard = 0
        while (guard < 20) {
            val currentPage = page
            val resp = withRateLimitRetry { api.getCampaigns(currentPage, 50) }
            resp.campaigns.orEmpty().forEach { c ->
                val id = c.id ?: return@forEach
                val bizId = c.business?.id
                if (bizId == null || bizId.toString() == prefs.ymBusinessId) ids.add(id)
            }
            val pages = resp.pager?.pagesCount ?: 1
            if (page >= pages) break
            page++
            guard++
        }
        return ids
    }

    /**
     * Яндекс Маркет: товары кабинета (basicPrice) + цены в магазинах (campaignPrice).
     * Цена, которую видит покупатель, — campaignPrice, если она задана, иначе basicPrice.
     */
    private suspend fun fetchYm(errors: MutableList<String>): YmFetched {
        val offers = fetchYmOffers()
        val api = ApiFactory.createYmApi(prefs.ymApiKey)

        val campaignIds: List<Long> = try {
            resolveYmCampaignIds(api)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errors.add(
                "Яндекс Маркет (магазины): ${e.friendlyMessage()}. " +
                    "Показана базовая цена — укажите Campaign ID в настройках"
            )
            emptyList()
        }

        val store = mutableMapOf<String, YmStorePrice>()
        for (cid in campaignIds) {
            try {
                var token: String? = null
                var guard = 0
                do {
                    val pageToken = token
                    val resp = withRateLimitRetry { api.getCampaignOffers(cid, YmOfferRequest(), pageToken, 200) }
                    resp.result?.offers?.forEach { o ->
                        val id = o.offerId ?: return@forEach
                        val campaignPrice = o.campaignPrice?.value?.takeIf { it > 0 }
                        val basePrice = o.basicPrice?.value?.takeIf { it > 0 }
                        val effective = campaignPrice ?: basePrice ?: return@forEach
                        val candidate = YmStorePrice(
                            price = effective,
                            basePrice = basePrice,
                            campaignPrice = campaignPrice,
                            discountBase = o.campaignPrice?.discountBase ?: o.basicPrice?.discountBase,
                            campaignId = cid,
                            status = o.status
                        )
                        val prev = store[id]
                        if (prev == null || isBetterYm(candidate, prev)) store[id] = candidate
                    }
                    token = resp.result?.paging?.nextPageToken?.takeIf { it.isNotBlank() }
                    guard++
                } while (token != null && guard < 200)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors.add("Яндекс Маркет (магазин $cid): ${e.friendlyMessage()}")
            }
        }
        return YmFetched(offers, store)
    }

    private suspend fun fetchOzon(errors: MutableList<String>): OzonFetched {
        val api = ApiFactory.createOzonApi(prefs.ozonClientId, prefs.ozonApiKey)
        val items = mutableListOf<JsonObject>()
        var cursor = ""
        var guard = 0
        do {
            val resp = withRateLimitRetry { api.getPrices(OzonPriceRequest(cursor = cursor)) }
            val page = resp.items ?: resp.result?.items ?: emptyList()
            items.addAll(page)
            val next = resp.cursor ?: resp.result?.cursor ?: ""
            cursor = if (page.isEmpty()) "" else next
            guard++
        } while (cursor.isNotEmpty() && guard < 200)

        val skuMap = mutableMapOf<String, Long>()
        val offerIds = items.mapNotNull { it.str("offer_id") }
        for (chunk in offerIds.chunked(500)) {
            try {
                val infoResp = withRateLimitRetry { api.getProductInfoList(OzonInfoListRequest(chunk)) }
                val infoItems = infoResp.items ?: infoResp.result?.items ?: emptyList()
                infoItems.forEach { info ->
                    val code = info.offer_id ?: return@forEach
                    val sku = info.sku?.takeIf { it > 0 }
                        ?: info.sources?.firstOrNull()?.sku?.takeIf { it > 0 }
                    if (sku != null) skuMap[code] = sku
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors.add("Ozon (SKU): ${e.friendlyMessage()}")
            }
        }
        return OzonFetched(items, skuMap)
    }

    private suspend fun fetchWbGoods(): List<WbGood> {
        val api = ApiFactory.createWbApi(prefs.wbToken)
        val all = mutableListOf<WbGood>()
        val limit = 1000
        var offset = 0
        var guard = 0
        while (guard < 100) {
            val page = withRateLimitRetry { api.getGoods(limit, offset) }.data?.listGoods ?: emptyList()
            all.addAll(page)
            if (page.size < limit) break
            offset += page.size
            guard++
        }
        return all
    }

    /**
     * Цена покупателя WB с учётом СПП из публичной витрины (best-effort).
     * Любая ошибка молча игнорируется — тогда используется цена из Seller API.
     */
    private suspend fun fetchWbPublicPrices(nmIds: List<Long>): Map<Long, Double> {
        val result = mutableMapOf<Long, Double>()
        if (nmIds.isEmpty()) return result
        val api = ApiFactory.createWbPublicApi()
        for (chunk in nmIds.chunked(50)) {
            try {
                val resp = api.getCards(1, "rub", "-1257786", 30, chunk.joinToString(";"))
                val products = resp.getAsJsonObject("data")?.getAsJsonArray("products")
                    ?: resp.getAsJsonArray("products")
                products?.forEach { el ->
                    val obj = el.asJsonObject
                    val id = obj.lng("id") ?: return@forEach
                    val sizes = obj.getAsJsonArray("sizes") ?: return@forEach
                    val kopecks = sizes.mapNotNull {
                        it.asJsonObject.getAsJsonObject("price")?.lng("product")
                    }.firstOrNull { it > 0 }
                    if (kopecks != null) result[id] = kopecks / 100.0
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // витрина недоступна — не критично
            }
        }
        return result
    }

    // ---------------- ОСНОВНАЯ СИНХРОНИЗАЦИЯ ----------------

    suspend fun syncAllMarketplaces(
        useWebView: Boolean = false,
        webViewOnlyForThresholds: Boolean = false,
        onProgress: (String) -> Unit = {}
    ): SyncResult = coroutineScope {
        val existingMap = dao.getAllProductsList().associateBy { it.vendorCode }
        val mergedMap = mutableMapOf<String, UnifiedProduct>()
        existingMap.forEach { (k, v) -> mergedMap[k] = v }

        val errors: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf<String>())

        val ymConfigured = prefs.ymApiKey.isNotEmpty() && prefs.ymBusinessId.isNotEmpty()
        val ozonConfigured = prefs.ozonClientId.isNotEmpty() && prefs.ozonApiKey.isNotEmpty()
        val wbConfigured = prefs.wbToken.isNotEmpty()

        if (!ymConfigured && !ozonConfigured && !wbConfigured) {
            return@coroutineScope SyncResult(
                existingMap.values.toList(),
                listOf("Не заполнены ключи ни одного маркетплейса (Настройки)"),
                0
            )
        }

        onProgress("Запрос API маркетплейсов...")

        // Каждый маркетплейс изолирован: сбой одного не отменяет остальные.
        val ymDeferred = async {
            if (ymConfigured) attempt("Яндекс Маркет", errors) { fetchYm(errors) } else null
        }
        val ozonDeferred = async {
            if (ozonConfigured) attempt("Ozon", errors) { fetchOzon(errors) } else null
        }
        val wbDeferred = async {
            if (wbConfigured) attempt("Wildberries", errors) { fetchWbGoods() } else null
        }

        val ymData = ymDeferred.await()
        val ozonData = ozonDeferred.await()
        val wbGoods = wbDeferred.await()
        val successfulSources = listOf(ymData, ozonData, wbGoods).count { it != null }

        // ---- Яндекс Маркет ----
        // В скобках — цена по API (магазин, иначе кабинет); перед скобками — цена на витрине.
        ymData?.let { ym ->
            val pages: List<YmPageRef> = if (useWebView) {
                ym.offers.mapNotNull { listed ->
                    val code = listed.offer.offerId
                    val threshold = existingMap[code]?.minBuyerPriceThreshold ?: 0.0
                    if (webViewOnlyForThresholds && threshold <= 0.0) return@mapNotNull null
                    // Адрес из API ненадёжен (другие идентификаторы карточки) — берём только заданную вручную ссылку.
                    val url = existingMap[code]?.ymPageUrl?.takeIf { it.isNotBlank() }
                        ?: return@mapNotNull null
                    YmPageRef(code, url)
                }
            } else emptyList()

            val storefront: Map<String, YmWebViewResult> = if (pages.isNotEmpty()) {
                try {
                    YmWebViewFetcher.fetchPricesBatch(context, pages) { done, total ->
                        onProgress("Витрина Маркета: $done из $total")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errors.add("Яндекс Маркет (витрина): ${e.friendlyMessage()}")
                    emptyMap()
                }
            } else {
                emptyMap()
            }

            ym.offers.forEach { listed ->
                val offer = listed.offer
                val code = offer.offerId
                val current = mergedMap[code] ?: UnifiedProduct(vendorCode = code, name = offer.name ?: code)
                val cabinetPrice = offer.basicPrice?.value
                val store = ym.storePrices[code]
                // Цена по API: цена магазина (campaignPrice), если задана, иначе базовая.
                val apiPrice = store?.price ?: cabinetPrice

                val old = existingMap[code]
                val sf = storefront[code]
                // Прошлая цена «с витрины» (отличается от цены API) не затирается при сбое WebView.
                val oldIsStorefront = old != null && old.ymBuyerPrice != null && old.ymBuyerPrice != old.ymPrice
                val cachedBuyer = if (oldIsStorefront) old?.ymBuyerPrice else null
                val buyer = sf?.price ?: cachedBuyer   // null — цена витрины неизвестна

                val debug = buildString {
                    append("Кабинет (basicPrice): ${fmtPrice(cabinetPrice)}")
                    offer.basicPrice?.discountBase?.let { append(" (зачёркнутая: ${it.toInt()})") }
                    if (store != null) {
                        append("\nМагазин ${store.campaignId} (campaignPrice): ")
                        append(if (store.campaignPrice != null) fmtPrice(store.campaignPrice) else "не задана")
                        append(" | статус ${store.status ?: "—"}")
                    } else {
                        append("\nЦена магазина не получена")
                    }
                    append("\nЦена API (в скобках): ${fmtPrice(apiPrice)} ")
                    append(if (store?.campaignPrice != null) "(цена магазина)" else "(базовая цена)")
                    append("\nВитрина (перед скобками): ")
                    append(
                        when {
                            sf != null && sf.price != null -> sf.debugStatus
                            sf != null -> "не получена — ${sf.debugStatus}"
                            cachedBuyer != null -> "кэш ${fmtPrice(cachedBuyer)}"
                            old?.ymPageUrl.isNullOrBlank() ->
                                "ссылка на карточку не задана — вставьте её (или Артикул Маркета) в карточке товара и нажмите «Считать цену с Маркета»"
                            else -> "не запрашивалась"
                        }
                    )
                    append("\nМаркет SKU (API): ${listed.marketSku ?: "—"}, модель: ${listed.modelId ?: "—"}")
                    append("\nСтраница: ${old?.ymPageUrl?.takeIf { it.isNotBlank() } ?: "не задана"}")
                }

                mergedMap[code] = current.copy(
                    name = offer.name ?: current.name,
                    ymPrice = apiPrice,
                    ymBuyerPrice = buyer,
                    ymRawDebug = debug,
                    ymMarketSku = listed.marketSku,
                    ymModelId = listed.modelId
                )
            }
        }

        // ---- Ozon ----
        ozonData?.let { data ->
            val rawItems = data.items
            val skuMap = data.skuMap

            val skusToFetch: List<Long> = if (useWebView) {
                rawItems.mapNotNull { rawObj ->
                    val code = rawObj.str("offer_id") ?: return@mapNotNull null
                    val sku = skuMap[code] ?: existingMap[code]?.ozonSku ?: return@mapNotNull null
                    val threshold = existingMap[code]?.minBuyerPriceThreshold ?: 0.0
                    if (webViewOnlyForThresholds && threshold <= 0.0) null else sku
                }.distinct()
            } else emptyList()

            val webViewPrices: Map<Long, OzonWebViewResult> = if (skusToFetch.isNotEmpty()) {
                try {
                    OzonWebViewFetcher.fetchPricesBatch(context, skusToFetch) { done, total, sku ->
                        onProgress("Витрина Ozon: $done из $total (SKU $sku)")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errors.add("Ozon (витрина): ${e.friendlyMessage()}")
                    emptyMap()
                }
            } else {
                emptyMap()
            }

            rawItems.forEach { rawObj ->
                val code = rawObj.str("offer_id") ?: return@forEach
                val productId = rawObj.lng("product_id")
                val priceObj = rawObj.getAsJsonObject("price")

                // Цена, которую можно менять через API (поле price)
                val editablePrice = priceObj?.dbl("price")
                // Цена продавца по API (не зачёркнутая): с учётом акций продавца, иначе обычная
                val apiPrice = priceObj?.dbl("marketing_seller_price") ?: editablePrice

                val old = existingMap[code]
                val sku = skuMap[code] ?: old?.ozonSku
                val wvRes = if (sku != null) webViewPrices[sku] else null

                // Прошлая цена «с картой» (отличается от цены API) не затирается при сбое WebView.
                val oldIsStorefront = old != null && old.ozonBuyerPrice != null && old.ozonBuyerPrice != old.ozonPrice
                val cachedBuyer = if (oldIsStorefront) old?.ozonBuyerPrice else null

                // Перед скобками: цена с картой Ozon (если карточка не показывает карту — обычная цена)
                val finalBuyerPrice = wvRes?.cardPrice ?: wvRes?.sitePrice ?: cachedBuyer   // null — цена витрины неизвестна

                val apiLine = "API: price=${fmtPrice(priceObj?.dbl("price"))}, " +
                    "old_price=${fmtPrice(priceObj?.dbl("old_price"))}, " +
                    "marketing_price=${fmtPrice(priceObj?.dbl("marketing_price"))}, " +
                    "marketing_seller_price=${fmtPrice(priceObj?.dbl("marketing_seller_price"))} " +
                    "→ в скобках ${fmtPrice(apiPrice)}"
                val statusLine = (wvRes?.debugStatus
                    ?: if (sku != null) "SKU: $sku | витрина не запрашивалась" + (if (cachedBuyer != null) ", кэш ${fmtPrice(cachedBuyer)}" else "") else "SKU не найден") +
                    "\n" + apiLine

                val current = mergedMap[code] ?: UnifiedProduct(vendorCode = code, name = code)
                mergedMap[code] = current.copy(
                    ozonProductId = productId ?: current.ozonProductId,
                    ozonSku = sku,
                    ozonSellerPrice = editablePrice ?: apiPrice,
                    ozonPrice = apiPrice,
                    ozonBuyerPrice = finalBuyerPrice,
                    ozonRawDebug = statusLine + "\n\n" + prettyGson.toJson(rawObj)
                )
            }
        }

        // ---- Wildberries ----
        wbGoods?.let { goods ->
            val publicPrices = attempt("Wildberries (витрина)", errors) {
                fetchWbPublicPrices(goods.map { it.nmID })
            } ?: emptyMap()

            goods.forEach { good ->
                val code = good.vendorCode
                val current = mergedMap[code] ?: UnifiedProduct(vendorCode = code, name = code)
                val size = good.sizes?.firstOrNull()
                val basePrice = size?.price
                val discounted = size?.discountedPrice ?: basePrice
                val buyerPrice = publicPrices[good.nmID] ?: size?.clubDiscountedPrice
                mergedMap[code] = current.copy(
                    wbNmId = good.nmID,
                    wbPrice = discounted,
                    wbBasePrice = basePrice,
                    wbDiscount = good.discount,
                    wbBuyerPrice = buyerPrice
                )
            }
        }

        // Пользователь мог поменять порог во время синхронизации — берём свежие значения из БД.
        val fresh = dao.getAllProductsList().associateBy { it.vendorCode }
        val finalList = mergedMap.values.map { p ->
            val f = fresh[p.vendorCode]
            if (f != null) {
                p.copy(
                    minBuyerPriceThreshold = f.minBuyerPriceThreshold,
                    lastAlertSignature = f.lastAlertSignature,
                    ymPageUrl = f.ymPageUrl
                )
            } else p
        }
        dao.insertAll(finalList)
        onProgress("")
        SyncResult(finalList, errors.toList(), successfulSources)
    }

    // ---------------- ИЗМЕНЕНИЕ ЦЕН ----------------

    suspend fun updateYmPrice(vendorCode: String, newPrice: Double) {
        val api = ApiFactory.createYmApi(prefs.ymApiKey)
        val resp = withRateLimitRetry {
            api.updatePrices(
                prefs.ymBusinessId,
                YmPriceUpdateRequest(listOf(YmOfferPriceUpdate(vendorCode, YmPriceInput(newPrice))))
            )
        }
        val status = resp?.status
        if (status != null && status != "OK") {
            throw IllegalStateException("Яндекс Маркет вернул статус $status")
        }
        dao.getProductByCode(vendorCode)?.let {
            dao.updateProduct(it.copy(ymPrice = newPrice, ymBuyerPrice = if (it.ymBuyerPrice == it.ymPrice) null else it.ymBuyerPrice))
        }
    }

    suspend fun updateOzonPrice(vendorCode: String, productId: Long, newPrice: Double) {
        val api = ApiFactory.createOzonApi(prefs.ozonClientId, prefs.ozonApiKey)
        val priceStr = Math.round(newPrice).toString()
        val resp = withRateLimitRetry {
            api.updatePrices(OzonPriceUpdateRequest(listOf(OzonPriceUpdateItem(vendorCode, productId, priceStr))))
        }
        // Ozon отвечает HTTP 200 даже при отказе — проверяем результат по каждому товару.
        val failed = resp?.result.orEmpty().filter { it.updated == false || !it.errors.isNullOrEmpty() }
        if (failed.isNotEmpty()) {
            val reason = failed.flatMap { it.errors.orEmpty() }
                .joinToString("; ") { "${it.code ?: ""} ${it.message ?: ""}".trim() }
                .ifBlank { "причина не указана" }
            throw IllegalStateException("Ozon не принял цену: $reason")
        }
        dao.getProductByCode(vendorCode)?.let { p ->
            // Витринную цену (WebView) не трогаем — она обновится при следующей синхронизации.
            val apiFollowsEditable = p.ozonPrice == null || p.ozonPrice == p.ozonSellerPrice
            dao.updateProduct(
                p.copy(
                    ozonSellerPrice = newPrice,
                    ozonPrice = if (apiFollowsEditable) newPrice else p.ozonPrice,
                    ozonBuyerPrice = if (p.ozonBuyerPrice == p.ozonPrice) null else p.ozonBuyerPrice
                )
            )
        }
    }

    /**
     * newPrice — желаемая цена ПОСЛЕ скидки продавца (та, что показана в приложении).
     * Скидка сохраняется, базовая цена пересчитывается.
     */
    suspend fun updateWbPrice(vendorCode: String, nmId: Long, newPrice: Double) {
        val product = dao.getProductByCode(vendorCode)
        val discount = (product?.wbDiscount ?: 0).coerceIn(0, 99)
        val basePrice: Long = if (discount == 0) {
            Math.round(newPrice)
        } else {
            Math.round(newPrice / (1.0 - discount / 100.0))
        }

        val api = ApiFactory.createWbApi(prefs.wbToken)
        val resp = withRateLimitRetry {
            api.uploadPrices(WbPriceUploadRequest(listOf(WbPriceUploadItem(nmId, basePrice.toInt(), discount))))
        }
        if (resp?.error == true) {
            throw IllegalStateException("Wildberries: " + (resp?.errorText ?: "ошибка загрузки цены"))
        }

        val newDiscounted = Math.round(basePrice * (1.0 - discount / 100.0)).toDouble()
        product?.let { p ->
            dao.updateProduct(
                p.copy(
                    wbPrice = newDiscounted,
                    wbBasePrice = basePrice.toDouble(),
                    wbBuyerPrice = p.wbBuyerPrice
                )
            )
        }
    }

    suspend fun saveThreshold(vendorCode: String, threshold: Double?) {
        dao.getProductByCode(vendorCode)?.let {
            dao.updateProduct(it.copy(minBuyerPriceThreshold = threshold))
        }
    }

    /** Адрес для экрана ручного считывания: заданная ссылка, иначе запасной вариант по данным API. */
    suspend fun getYmStartUrl(vendorCode: String): String {
        val p = dao.getProductByCode(vendorCode)
        return p?.ymPageUrl?.takeIf { it.isNotBlank() }
            ?: YmWebViewFetcher.defaultUrl(p?.ymModelId, p?.ymMarketSku)
    }

    suspend fun saveYmPageUrl(vendorCode: String, url: String?) {
        dao.getProductByCode(vendorCode)?.let {
            dao.updateProduct(it.copy(ymPageUrl = YmWebViewFetcher.normalizePageInput(url)))
        }
    }

    /** Цена с витрины Маркета, считанная вручную (экран «Считать цену с Маркета»). */
    suspend fun saveYmStorefrontPrice(vendorCode: String, price: Double) {
        dao.getProductByCode(vendorCode)?.let { p ->
            dao.updateProduct(
                p.copy(
                    ymBuyerPrice = price,
                    ymRawDebug = (p.ymRawDebug ?: "") + "\nВитрина считана вручную: ${price.toInt()} ₽"
                )
            )
        }
    }

    suspend fun setAlertSignature(vendorCode: String, signature: String?) {
        dao.getProductByCode(vendorCode)?.let {
            dao.updateProduct(it.copy(lastAlertSignature = signature))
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
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)

        NotificationManagerCompat.from(context).notify(id, builder.build())
    }
}

class PriceCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        return try {
            val prefs = PrefsManager(applicationContext)
            val repo = PriceRepository(applicationContext)

            // Ozon-витрина в фоне — только по желанию и только для товаров с порогом.
            val result = repo.syncAllMarketplaces(
                useWebView = prefs.bgOzonWebViewEnabled,
                webViewOnlyForThresholds = true
            )

            // Ни один маркетплейс не ответил — данные устарели, пробуем позже.
            if (result.successfulSources == 0 && result.errors.isNotEmpty()) {
                return Result.retry()
            }

            result.products.forEach { product ->
                val threshold = product.minBuyerPriceThreshold?.takeIf { it > 0 }
                if (threshold == null) {
                    if (product.lastAlertSignature != null) repo.setAlertSignature(product.vendorCode, null)
                    return@forEach
                }

                val drops = mutableListOf<String>()
                (product.ymBuyerPrice ?: product.ymPrice)?.takeIf { it < threshold }?.let { drops.add("ЯМ: ${it.toInt()}₽") }
                (product.ozonBuyerPrice ?: product.ozonPrice)?.takeIf { it < threshold }?.let { drops.add("Ozon: ${it.toInt()}₽") }
                (product.wbBuyerPrice ?: product.wbPrice)?.takeIf { it < threshold }?.let { drops.add("WB: ${it.toInt()}₽") }

                val signature = if (drops.isEmpty()) null else drops.joinToString("|")
                // Уведомляем только при изменении ситуации, а не каждые 30 минут.
                if (signature != product.lastAlertSignature) {
                    if (signature != null) {
                        NotificationHelper.showPriceAlert(
                            applicationContext,
                            product.vendorCode.hashCode(),
                            "Цена ниже порога (${threshold.toInt()}₽): ${product.name}",
                            drops.joinToString(" | ")
                        )
                    }
                    repo.setAlertSignature(product.vendorCode, signature)
                }
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.retry()
        }
    }
}
