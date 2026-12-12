package com.example.pricemonitor

import com.google.gson.JsonObject
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.*

// ================= DTO МОДЕЛИ: ЯНДЕКС МАРКЕТ =================
data class YmOfferRequest(val limit: Int = 200)
data class YmOfferResponse(val result: YmOfferResult?)
data class YmOfferResult(val offerMappings: List<YmOfferMapping>?)
data class YmOfferMapping(val offer: YmOffer?)
data class YmOffer(
    val offerId: String,
    val name: String?,
    val basicPrice: YmBasicPrice?
)
data class YmBasicPrice(val value: Double?, val discountBase: Double?)

data class YmPriceUpdateRequest(val offers: List<YmOfferPriceUpdate>)
data class YmOfferPriceUpdate(val offerId: String, val price: YmPriceInput)
data class YmPriceInput(val value: Double, val currencyId: String = "RUR")

// ================= DTO МОДЕЛИ: OZON SELLER API =================
data class OzonPriceRequest(
    val cursor: String = "",
    val filter: OzonFilter = OzonFilter(),
    val limit: Int = 1000
)
data class OzonFilter(val visibility: String = "ALL")
data class OzonPriceResponse(
    val items: List<JsonObject>?,
    val result: OzonPriceResultWrapper?
)
data class OzonPriceResultWrapper(val items: List<JsonObject>?)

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

// ================= DTO МОДЕЛИ: WILDBERRIES =================
data class WbGoodsResponse(val data: WbGoodsData?)
data class WbGoodsData(val listGoods: List<WbGood>?)
data class WbGood(
    val nmID: Long,
    val vendorCode: String,
    val sizes: List<WbSize>?
)
data class WbSize(
    val price: Double?,
    val discountedPrice: Double?,
    val clubDiscountedPrice: Double?
)

data class WbPriceUploadRequest(val data: List<WbPriceUploadItem>)
data class WbPriceUploadItem(val nmID: Long, val price: Int, val discount: Int = 0)

// ================= ИНТЕРФЕЙСЫ RETROFIT =================
interface YandexMarketApi {
    @POST("v2/businesses/{businessId}/offer-mappings")
    suspend fun getOffers(@Path("businessId") businessId: String, @Body body: YmOfferRequest): YmOfferResponse

    @POST("v2/businesses/{businessId}/offer-prices/updates")
    suspend fun updatePrices(@Path("businessId") businessId: String, @Body body: YmPriceUpdateRequest)
}

interface OzonApi {
    @POST("v5/product/info/prices")
    suspend fun getPrices(@Body body: OzonPriceRequest): OzonPriceResponse

    @POST("v3/product/info/list")
    suspend fun getProductInfoList(@Body body: OzonInfoListRequest): OzonInfoListResponse

    @POST("v1/product/import/prices")
    suspend fun updatePrices(@Body body: OzonPriceUpdateRequest)
}

interface OzonPublicApi {
    @GET("api/entrypoint-api.bx/page/json/v2")
    suspend fun getProductPage(@Query("url") url: String): JsonObject
}

interface WildberriesApi {
    @GET("api/v2/list/goods/filter")
    suspend fun getGoods(@Query("limit") limit: Int = 1000): WbGoodsResponse

    @POST("api/v2/upload/task")
    suspend fun uploadPrices(@Body body: WbPriceUploadRequest)
}

// ================= ФАБРИКА КЛИЕНТОВ =================
object ApiFactory {
    fun createYmApi(apiKey: String): YandexMarketApi {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request().newBuilder().addHeader("Api-Key", apiKey).build()
            chain.proceed(req)
        }.build()
        return Retrofit.Builder()
            .baseUrl("https://api.partner.market.yandex.ru/")
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(YandexMarketApi::class.java)
    }

    fun createOzonApi(clientId: String, apiKey: String): OzonApi {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .addHeader("Client-Id", clientId)
                .addHeader("Api-Key", apiKey)
                .build()
            chain.proceed(req)
        }.build()
        return Retrofit.Builder()
            .baseUrl("https://api-seller.ozon.ru/")
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(OzonApi::class.java)
    }

    fun createOzonPublicApi(): OzonPublicApi {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
                .addHeader("Accept", "application/json")
                .build()
            chain.proceed(req)
        }.build()
        return Retrofit.Builder()
            .baseUrl("https://www.ozon.ru/")
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(OzonPublicApi::class.java)
    }

    fun createWbApi(token: String): WildberriesApi {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request().newBuilder().addHeader("Authorization", token).build()
            chain.proceed(req)
        }.build()
        return Retrofit.Builder()
            .baseUrl("https://discounts-prices-api.wildberries.ru/")
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(WildberriesApi::class.java)
    }
}
