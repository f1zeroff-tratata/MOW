package com.example.pricemonitor

import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.*
import java.io.IOException
import java.util.concurrent.TimeUnit

// ================= DTO МОДЕЛИ: ЯНДЕКС МАРКЕТ =================
// Тело запроса offer-mappings пустое: limit и page_token передаются query-параметрами.
class YmOfferRequest
data class YmOfferResponse(val result: YmOfferResult?)
data class YmOfferResult(val paging: YmPaging?, val offerMappings: List<YmOfferMapping>?)
data class YmPaging(val nextPageToken: String?)
data class YmOfferMapping(val offer: YmOffer?, val mapping: YmMapping?)
data class YmMapping(val marketSku: Long?, val marketModelId: Long?)
data class YmOffer(
    val offerId: String,
    val name: String?,
    val basicPrice: YmBasicPrice?
)
data class YmBasicPrice(val value: Double?, val discountBase: Double?)

// Магазины (кампании) и цены, установленные в конкретном магазине
data class YmCampaignsResponse(val campaigns: List<YmCampaign>?, val pager: YmPager?)
data class YmCampaign(val id: Long?, val domain: String?, val placementType: String?, val business: YmBusiness?)
data class YmBusiness(val id: Long?, val name: String?)
data class YmPager(val pagesCount: Int?)
data class YmCampaignOffersResponse(val result: YmCampaignOffersResult?)
data class YmCampaignOffersResult(val paging: YmPaging?, val offers: List<YmCampaignOffer>?)
data class YmCampaignOffer(
    val offerId: String?,
    val basicPrice: YmBasicPrice?,
    /** Цена, установленная в отдельном магазине: переопределяет basicPrice. */
    val campaignPrice: YmBasicPrice?,
    val status: String?
)

data class YmPriceUpdateRequest(val offers: List<YmOfferPriceUpdate>)
data class YmOfferPriceUpdate(val offerId: String, val price: YmPriceInput)
data class YmPriceInput(val value: Double, val currencyId: String = "RUR")
data class YmStatusResponse(val status: String?)

// ================= DTO МОДЕЛИ: OZON SELLER API =================
data class OzonPriceRequest(
    val cursor: String = "",
    val filter: OzonFilter = OzonFilter(),
    val limit: Int = 1000
)
data class OzonFilter(val visibility: String = "ALL")
data class OzonPriceResponse(
    val items: List<JsonObject>?,
    val result: OzonPriceResultWrapper?,
    val cursor: String?
)
data class OzonPriceResultWrapper(val items: List<JsonObject>?, val cursor: String?)

data class OzonInfoListRequest(val offer_id: List<String>)
data class OzonInfoListResponse(val items: List<OzonProductInfoItem>?, val result: OzonInfoListWrapper?)
data class OzonInfoListWrapper(val items: List<OzonProductInfoItem>?)
data class OzonProductInfoItem(
    val id: Long?,
    val offer_id: String?,
    val sku: Long?,
    val sources: List<OzonSourceItem>?
)
data class OzonSourceItem(val sku: Long?)

data class OzonPriceUpdateRequest(val prices: List<OzonPriceUpdateItem>)
data class OzonPriceUpdateItem(
    val offer_id: String,
    val product_id: Long,
    val price: String,
    val old_price: String = "0"
)
data class OzonPriceUpdateResponse(val result: List<OzonPriceUpdateResult>?)
data class OzonPriceUpdateResult(
    val offer_id: String?,
    val updated: Boolean?,
    val errors: List<OzonPriceUpdateError>?
)
data class OzonPriceUpdateError(val code: String?, val message: String?)

// ================= DTO МОДЕЛИ: WILDBERRIES =================
data class WbGoodsResponse(val data: WbGoodsData?)
data class WbGoodsData(val listGoods: List<WbGood>?)
data class WbGood(
    val nmID: Long,
    val vendorCode: String,
    val discount: Int?,
    val sizes: List<WbSize>?
)
data class WbSize(
    val price: Double?,
    val discountedPrice: Double?,
    val clubDiscountedPrice: Double?
)

data class WbPriceUploadRequest(val data: List<WbPriceUploadItem>)
data class WbPriceUploadItem(val nmID: Long, val price: Int, val discount: Int = 0)
data class WbUploadResponse(val error: Boolean?, val errorText: String?)

// ================= ИНТЕРФЕЙСЫ RETROFIT =================
interface YandexMarketApi {
    @POST("v2/businesses/{businessId}/offer-mappings")
    suspend fun getOffers(
        @Path("businessId") businessId: String,
        @Body body: YmOfferRequest,
        @Query("page_token") pageToken: String?,
        @Query("limit") limit: Int
    ): YmOfferResponse

    @GET("v2/campaigns")
    suspend fun getCampaigns(
        @Query("page") page: Int,
        @Query("pageSize") pageSize: Int
    ): YmCampaignsResponse

    @POST("v2/campaigns/{campaignId}/offers")
    suspend fun getCampaignOffers(
        @Path("campaignId") campaignId: Long,
        @Body body: YmOfferRequest,
        @Query("pageToken") pageToken: String?,
        @Query("limit") limit: Int
    ): YmCampaignOffersResponse

    @POST("v2/businesses/{businessId}/offer-prices/updates")
    suspend fun updatePrices(
        @Path("businessId") businessId: String,
        @Body body: YmPriceUpdateRequest
    ): YmStatusResponse?
}

interface OzonApi {
    @POST("v5/product/info/prices")
    suspend fun getPrices(@Body body: OzonPriceRequest): OzonPriceResponse

    @POST("v3/product/info/list")
    suspend fun getProductInfoList(@Body body: OzonInfoListRequest): OzonInfoListResponse

    @POST("v1/product/import/prices")
    suspend fun updatePrices(@Body body: OzonPriceUpdateRequest): OzonPriceUpdateResponse?
}

interface WildberriesApi {
    @GET("api/v2/list/goods/filter")
    suspend fun getGoods(
        @Query("limit") limit: Int,
        @Query("offset") offset: Int
    ): WbGoodsResponse

    @POST("api/v2/upload/task")
    suspend fun uploadPrices(@Body body: WbPriceUploadRequest): WbUploadResponse?
}

/** Публичная витрина WB (цена покупателя с учётом СПП). Используется как best-effort. */
interface WbPublicApi {
    @GET("cards/v4/detail")
    suspend fun getCards(
        @Query("appType") appType: Int,
        @Query("curr") curr: String,
        @Query("dest") dest: String,
        @Query("spp") spp: Int,
        @Query("nm", encoded = true) nm: String
    ): JsonObject
}

// ================= ФАБРИКА КЛИЕНТОВ =================
object ApiFactory {
    private fun client(headers: Map<String, String>): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            .writeTimeout(40, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val builder = chain.request().newBuilder()
                headers.forEach { (k, v) -> builder.header(k, v) }
                chain.proceed(builder.build())
            }
            .build()

    private inline fun <reified T> build(baseUrl: String, headers: Map<String, String>): T =
        Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client(headers))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(T::class.java)

    fun createYmApi(apiKey: String): YandexMarketApi =
        build("https://api.partner.market.yandex.ru/", mapOf("Api-Key" to apiKey))

    fun createOzonApi(clientId: String, apiKey: String): OzonApi =
        build("https://api-seller.ozon.ru/", mapOf("Client-Id" to clientId, "Api-Key" to apiKey))

    fun createWbApi(token: String): WildberriesApi =
        build("https://discounts-prices-api.wildberries.ru/", mapOf("Authorization" to token))

    fun createWbPublicApi(): WbPublicApi =
        build(
            "https://card.wb.ru/",
            mapOf(
                "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
                "Accept" to "application/json"
            )
        )
}

// ================= ВСПОМОГАТЕЛЬНОЕ =================

/** Повторяет запрос при HTTP 429 (лимиты API) с нарастающей паузой. */
suspend fun <T> withRateLimitRetry(maxAttempts: Int = 4, block: suspend () -> T): T {
    var attempt = 0
    var pause = 1500L
    while (true) {
        try {
            return block()
        } catch (e: HttpException) {
            attempt++
            if (e.code() != 429 || attempt >= maxAttempts) throw e
            delay(pause)
            pause *= 2
        }
    }
}

/** Понятный текст ошибки для пользователя (с телом ответа сервера для HTTP-ошибок). */
fun Throwable.friendlyMessage(): String = when (this) {
    is HttpException -> {
        val body = runCatching { response()?.errorBody()?.string() }
            .getOrNull()
            ?.replace(Regex("\\s+"), " ")
            ?.take(250)
        "HTTP ${code()}" + if (!body.isNullOrBlank()) ": $body" else ""
    }
    is IOException -> "нет связи с сервером (${message ?: javaClass.simpleName})"
    else -> message ?: javaClass.simpleName
}
